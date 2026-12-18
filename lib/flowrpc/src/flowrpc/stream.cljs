(ns flowrpc.stream
  "Missionary-native SSE flow. Handles :full/:patch diff reconstruction client-side.
   Browser EventSource manages reconnection automatically."
  (:require
   [missionary.core :as m]
   [flowrpc.patch :as patch]
   [flowrpc.transit :as transit]))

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
