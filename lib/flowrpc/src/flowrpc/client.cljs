(ns flowrpc.client
  "Browser adapter: query returns a Missionary flow; command returns
  a Promise. Framework-free — a query composes with plain missionary,
  and flowdom reads it directly: (rx (? messages))."
  (:require
   [promesa.core :as p]
   [flowrpc.args :as args]
   [flowrpc.stream :as stream]
   [flowrpc.transit :as transit]))

(defn query
  "Returns a Missionary flow backed by an SSE connection.

   The flow is COLD and lazy: nothing connects until a consumer runs
   it, each consumer is its own connection, and cancelling
   disconnects. In flowdom every ? cell is one consumer, so a query
   read in one rx block gets the mount/unmount = connect/disconnect
   lifecycle for free. To fan the answer out to several readers over
   ONE connection, read it through one rx — rx blocks are
   m/signal-shared:

       (let [msgs (rx (? (chat/messages)))]   ;; one connection
         ... (? msgs) ... (? msgs) ...)       ;; any number of readers

   (Create the query outside the rx body that reads it — an rx re-run
   rebuilds whatever it constructs, and a rebuilt query is a fresh
   connection.)

   Args may mix plain values, watchable refs (any IWatchable, e.g. a
   plain atom) and continuous flows (e.g. an unwrapped flowdom rx): the
   query FOLLOWS refs and flows — when one changes, the connection is
   closed and reopened with the newly resolved args (equal values dedup
   with =, no reconnect). Unambiguous because plain args must be
   transit-serializable data, which a ref or flow never is. A flow
   emitting the pending marker (an rx whose dependency has no value yet)
   keeps the query silent, like `unresolved`.

   Until the first result arrives the flow has emitted nothing, which
   an rx reading it surfaces as pending — render 'connecting…' with an
   enclosing :fallback. A followed ref holding `unresolved` (see below)
   keeps the query silent entirely.

   A followed ref CHANGING is silent by default: readers keep the
   stale answer until the new connection's first value. Include the
   `loading-visible` sentinel among the args to surface each refetch
   as loading instead — see its docstring."
  [fn-id & args]
  (assert (symbol? fn-id) "query requires a symbol")
  (args/follow-args (vec args) #(stream/sse-flow fn-id %)))

(def unresolved
  "Initial value for a selection ref that queries follow: the value
  isn't known YET (distinct from nil = resolved to nothing). While a
  followed ref holds this, the query emits nothing — loading holds,
  and the query is never asked the wrong (initial) question. Use it
  when a query's argument derives from another query's answer."
  args/unresolved)

(def loading-visible
  "Sentinel: include it anywhere in a query's args to surface
  refetches as loading. Each (re)connect emits :flowdom.rx/pending —
  flowdom's pending protocol — before the answer, so readers re-enter
  loading on a followed ref's change instead of holding the stale
  answer. Off by default: omit for stale-while-refetch."
  args/loading-visible)

(def loading-value
  "(loading-value x) anywhere in a query's args: the placeholder is
  emitted before the query's FIRST answer, wrapped as
  [:flowdom.rx/loading x] — flowdom's loading-with-value form. `?`
  hands the wrapper through (no suspense), `flowdom.rx/value`
  unwraps it for rendering, `loading?<` reads true while it is
  current — the placeholder stays distinguishable from answers.
  First answer only: refetches do not re-emit it. Composes with
  `loading-visible` (placeholder initially, loading marker on
  refetches)."
  args/loading-value)

(defn command
  "Sends a POST to /api/command. Returns a Promise resolving to the result."
  [fn-id & args]
  (let [fq (cond
             (symbol? fn-id) (if (namespace fn-id)
                               (str fn-id)
                               (throw (js/Error. "command requires a qualified symbol")))
             (string? fn-id) fn-id
             :else           (throw (js/Error. "command requires a symbol or string")))]
    (-> (js/fetch "/api/command"
                  (clj->js {:method  "POST"
                            :headers {"content-type" "application/transit+json"
                                      "accept"       "application/transit+json"}
                            :body    (transit/write {:fn-name fq :args (vec args)})}))
        (p/then (fn [^js resp]
                  (-> (.text resp)
                      (p/then transit/read)
                      (p/then (fn [data]
                                (if (:ok data)
                                  (:result data)
                                  (p/rejected (ex-info "command failed" data)))))))))))
