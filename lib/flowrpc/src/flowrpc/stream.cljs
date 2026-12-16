(ns flowrpc.stream
  "Missionary-native SSE flow. Handles :full/:patch diff reconstruction client-side.
   Browser EventSource manages reconnection automatically."
  (:require
   [missionary.core :as m]
   [flowrpc.patch :as patch]
   [flowrpc.transit :as transit])
  (:import
   [missionary Cancelled]))

(defn diff-xf
  "Stateful transducer: reconstructs full values from :full/:patch SSE
   events, emitting the full reconstructed value on each step. An
   [:exception data] event THROWS — inside m/eduction that fails the
   flow, so the error reaches whatever is reading the query (in
   flowdom: an Err value, caught by the nearest :error-boundary).

   nil is a VALUE, not absence: a query may legitimately answer nil
   (\"no current check-in\"). Both :full and :patch may resolve to nil,
   so presence is tracked with a sentinel, never nilness.
   A :patch arriving before any :full (a mid-stream join)
   is dropped; the server re-sends a :full on reconnect.
   Public for tests; sse-flow is the consumer."
  []
  (fn [rf]
    (let [prev (atom ::none)]
      (fn
        ([] (rf))
        ([r] (rf r))
        ([r [type data]]
         (when (= type :exception)
           (throw (ex-info "flowrpc: query stream failed"
                           {:flowrpc/error data})))
         (if (= type :full)
           (do (reset! prev data) (rf r data))
           (let [p @prev]
             (if (= p ::none)
               r
               (let [v (patch/apply-patch p data)]
                 (reset! prev v)
                 (rf r v))))))))))

(defn watchable?
  "True for a deref-able watchable ref (a plain atom, or anything
  IWatchable + IDeref). Query args must otherwise be
  transit-serializable data, so a watchable among them is unambiguous:
  it means follow it."
  [x]
  (and (satisfies? IWatchable x) (satisfies? IDeref x)))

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
  IDeref
  (-deref [_] v))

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
  vectors are deduplicated with CLJS =, so an equal value does not
  re-run. While any resolved arg is `unresolved` — or a flow emits the
  pending marker (an rx whose own dependency has no value yet) —
  nothing emits and make-flow is not called.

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

(defn sse-flow
  "Returns a Missionary flow backed by an SSE connection, handling
   :full/:patch diff reconstruction.

   Failures FAIL the flow (via diff-xf) so they reach the reader —
   in flowdom, the nearest :error-boundary: a server-side exception
   event, a transit decode failure, and a permanently-closed
   EventSource (non-200 response — e.g. an expired session — makes
   the browser give up silently otherwise). Transient drops are left
   to EventSource's own reconnection: the server re-sends a :full on
   reconnect, so the diff state heals itself."
  [fn-name args]
  (let [qs  (transit/write {:fn-name fn-name :args args})
        url (str "/api/query?q=" (js/encodeURIComponent qs))]
    (->> (m/observe
          (fn [emit!]
            (let [es (js/EventSource. url)
                  decode! (fn [type e]
                            (try
                              (emit! [type (transit/read (.-data e))])
                              (catch :default ex
                                (emit! [:exception {:message (str "transit decode failed (" (name type) "): " ex)}]))))]
              (.addEventListener es "full"  #(decode! :full %))
              (.addEventListener es "patch" #(decode! :patch %))
              (.addEventListener es "exception"
                                 (fn [e]
                                   (emit! [:exception
                                           (try (transit/read (.-data e))
                                                (catch :default _ {:message (str (.-data e))}))])))
              (.addEventListener es "error"
                                 (fn [_]
                                   ;; readyState CONNECTING (0) = the browser is
                                   ;; retrying — let it. CLOSED (2) = it gave up
                                   ;; (non-200); nothing will ever arrive.
                                   (when (= (.-readyState es) js/EventSource.CLOSED)
                                     (emit! [:exception {:message "connection closed by the browser (non-200 response?)"}]))))
              (fn [] (.close es)))))
         (m/eduction (diff-xf)))))
