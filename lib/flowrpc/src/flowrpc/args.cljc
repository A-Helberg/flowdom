(ns flowrpc.args
  "Reactive query arguments: `follow-args` and its sentinels. Shared by
   the browser client, which feeds the resolved args to an SSE
   connection, and by any JVM caller that runs a query in-process, so
   both follow refs and flows the same way."
  (:require
   [missionary.core :as m])
  (:import
   [missionary Cancelled]))

(defn watchable?
  "True for a deref-able watchable ref (a plain atom, or anything
  IWatchable + IDeref; on the JVM, any IRef). Query args must otherwise
  be transit-serializable data, so a watchable among them is
  unambiguous: it means follow it."
  [x]
  #?(:clj  (instance? clojure.lang.IRef x)
     :cljs (and (satisfies? IWatchable x) (satisfies? IDeref x))))

(defn flow?
  "True for a missionary flow among query args — a continuous flow such
  as an unwrapped flowdom rx. Like a watchable, a flow is unambiguous
  among args because plain args must be transit-serializable data: a
  flow is ifn but is not a collection, keyword or symbol (those are ifn
  too, yet are data). Followed like a watchable, but its emissions are
  the resolved values directly — no deref."
  [x]
  (and (ifn? x)
       (not (coll? x))
       (not (keyword? x))
       (not (symbol? x))))

(def unresolved
  "Initial value for a followed ref whose value isn't known YET
  (distinct from nil = resolved to nothing). While any followed ref
  resolves to this, the query emits nothing — an enclosing rx stays
  pending (loading holds), and the query is never asked the wrong
  (initial) question. That kills the loading → wrong-answer flash when
  a query argument derives from another query's answer."
  ::unresolved)

(def loading-visible
  "Sentinel: include it anywhere in a query's args to make refetches
  visible. By default a followed ref changing is silent — the flow
  simply doesn't emit until the new connection's first value, so
  readers keep the stale answer. With the sentinel, each (re)connect
  first emits the keyword :flowdom.rx/pending — flowdom's pending
  protocol — so flowdom readers re-enter loading (the nearest
  :fallback renders, loading?< reads true) until the answer arrives.
  flowrpc does not depend on flowdom: the marker is a plain keyword,
  and a raw missionary consumer that opts in must expect it among the
  emissions. `unresolved` refs still emit nothing at all — 'not asked
  yet' is not 'loading'."
  ::loading-visible)

(deftype LoadingValue [v]
  #?(:clj clojure.lang.IDeref :cljs IDeref)
  (#?(:clj deref :cljs -deref) [_] v))

(defn loading-value
  "Wrap a placeholder: include (loading-value x) anywhere in a
  query's args and [:flowdom.rx/loading x] — flowdom's
  loading-with-value form — is emitted before the query's FIRST
  answer. The wrapper travels the value channel: readers get it from
  ? as-is (check flowdom.rx/loading?, unwrap with flowdom.rx/value),
  loading?< reads true while it is current, and answers arrive bare —
  the placeholder stays distinguishable. First answer only: a refetch
  (followed ref change) does not re-emit it — readers hold the stale
  answer as usual, or see the pending marker if `loading-visible` is
  also passed (the two compose: placeholder initially, loading on
  refetches; the first connect emits the placeholder, which preempts
  the marker). `unresolved` refs still emit nothing at all."
  [v]
  (->LoadingValue v))

(def ^:private pending-marker :flowdom.rx/pending)

(defn- wrap-loading
  "flowdom's loading-with-value form, as plain data — flowrpc does
  not depend on flowdom, same deal as the pending marker."
  [x]
  [:flowdom.rx/loading x])

(defn follow-args
  "Builds (make-flow resolved-args), where `args` may mix plain values,
  watchable refs and continuous flows (e.g. an unwrapped flowdom rx).
  With no refs or flows this is just (make-flow args). With them, the
  returned flow FOLLOWS them: whenever a watched ref or flow emits a
  new value, the current inner flow is cancelled and make-flow re-runs
  with the newly resolved args — missionary's switch. Resolved arg
  vectors are deduplicated with =, so an equal value does not re-run.
  While any resolved arg is `unresolved` — or a flow emits the pending
  marker (an rx whose own dependency has no value yet) — nothing emits
  and make-flow is not called.

  The `loading-visible` sentinel and a `(loading-value x)` wrapper
  are filtered from `args`. They govern two different moments:
  loading-value is what precedes the FIRST answer ever (the
  placeholder, once); loading-visible marks every (re)connect with
  the pending marker. They compose — placeholder initially, loading
  on refetches — and on the first connect the placeholder preempts
  the marker. The emission and the switch are the same event — there
  is no ref list to keep in sync and no race.

  The Cancelled catch is missionary's switch idiom: cancelling the
  superseded branch raises Cancelled inside it, which would otherwise
  crash the whole flow; yielding (m/amb) — the empty flow — instead
  lets the switch proceed."
  [args make-flow]
  (let [visible? (boolean (some #{loading-visible} args))
        lv       (some #(when (instance? LoadingValue %) %) args)
        args     (into [] (remove #(or (= loading-visible %)
                                       (instance? LoadingValue %)))
                       args)
        prepend  (fn [x flow] (m/ap (m/amb x (m/?> flow))))]
    (if-not (some #(or (watchable? %) (flow? %)) args)
      (cond
        lv       (prepend (wrap-loading @lv) (make-flow args))
        visible? (prepend pending-marker (make-flow args))
        :else    (make-flow args))
      (let [args< (apply m/latest vector
                         (map #(cond (watchable? %) (m/watch %)
                                     (flow? %)      %
                                     :else          (m/cp %))
                              args))]
        (m/ap
         ;; per-run state: has this run connected before? (the prefix
         ;; above the first fork runs once per process)
         (let [connected* (atom false)]
           (let [vs (m/?< (m/eduction (dedupe) args<))]
             (if (some #(or (= unresolved %) (= pending-marker %)) vs)
               (m/amb)
               (let [first? (not @connected*)
                     _      (reset! connected* true)
                     inner  (cond
                              (and first? lv) (prepend (wrap-loading @lv) (make-flow vs))
                              visible?        (prepend pending-marker (make-flow vs))
                              :else           (make-flow vs))]
                 (try
                   (m/?< inner)
                   (catch Cancelled _ (m/amb))))))))))))
