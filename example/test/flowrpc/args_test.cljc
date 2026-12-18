(ns flowrpc.args-test
  "follow-args, run on both platforms: the browser client and JVM
  callers share it, so the same cases must hold on each."
  (:require [clojure.test :refer [deftest is]]
            [missionary.core :as m]
            [flowrpc.args :as args]))

(defn- forever
  "A flow that emits `v` once, then stays alive until cancelled —
  the shape of an SSE connection."
  [v]
  (m/ap (m/amb v (m/? m/never))))

(defn- consume!
  "Runs `flow`, conj'ing emissions into the returned :seen atom.
  Cancelling a running flow makes it FAIL with Cancelled — normal
  missionary termination, not an error — so failures only flunk the
  test when they arrive before we cancelled."
  [flow]
  (let [seen       (atom [])
        cancelled? (atom false)
        cancel     ((m/reduce (fn [_ v] (swap! seen conj v) nil) nil flow)
                    (fn [_] nil)
                    (fn [e] (when-not @cancelled?
                              (is false (str "flow failed early: " (ex-message e))))))]
    {:seen    seen
     :cancel! (fn [] (reset! cancelled? true) (cancel))}))

(deftest plain-args-pass-straight-through
  (let [made (atom [])
        {:keys [seen]} (consume!
                        (args/follow-args [1 "a"]
                                          (fn [vs] (swap! made conj vs) (m/seed [vs]))))]
    (is (= [[1 "a"]] @made) "make-flow called once with plain args")
    (is (= [[1 "a"]] @seen))))

(deftest watchable-arg-switches-the-flow
  (let [room   (atom "general")
        starts (atom [])
        {:keys [seen cancel!]} (consume!
                                (args/follow-args ["x" room]
                                                  (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= [["x" "general"]] @seen) "initial resolution emitted synchronously")
    (reset! room "random")
    (is (= [["x" "general"] ["x" "random"]] @seen)
        "ref change cancelled the old flow and started a new one")
    (is (= 2 (count @starts)))
    (cancel!)))

(deftest equal-values-do-not-restart
  (let [room   (atom "general")
        starts (atom [])
        {:keys [cancel!]} (consume!
                           (args/follow-args [room]
                                             (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= 1 (count @starts)))
    (reset! room "general") ;; watchers fire (atom semantics), but = dedups
    (is (= 1 (count @starts)) "resetting to an equal value does not reconnect")
    (cancel!)))

(deftest unresolved-refs-keep-the-query-silent
  (let [sel    (atom args/unresolved)
        starts (atom [])
        {:keys [seen cancel!]} (consume!
                                (args/follow-args ["x" sel]
                                                  (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= [] @seen) "nothing emitted while unresolved")
    (is (= [] @starts) "make-flow never called — no connection, no wrong question")
    (reset! sel "id-1")
    (is (= [["x" "id-1"]] @seen) "resolution starts the flow")
    (is (= [["x" "id-1"]] @starts))
    (cancel!)))

(deftest back-to-unresolved-cancels-the-inner-flow
  (let [sel     (atom "a")
        stopped (atom 0)
        {:keys [cancel!]} (consume!
                           (args/follow-args [sel]
                                             (fn [_vs]
                                               (m/observe (fn [emit!]
                                                            (emit! :v)
                                                            (fn [] (swap! stopped inc)))))))]
    (is (= 0 @stopped))
    (reset! sel args/unresolved)
    (is (= 1 @stopped) "flipping back to unresolved tore down the connection")
    (cancel!)))

(deftest cancelling-the-consumer-stops-the-inner-flow
  (let [room    (atom "a")
        stopped (atom 0)
        {:keys [cancel!]} (consume!
                           (args/follow-args [room]
                                             (fn [_vs]
                                               (m/observe (fn [emit!]
                                                            (emit! :v)
                                                            (fn [] (swap! stopped inc)))))))]
    (is (= 0 @stopped))
    (reset! room "b")
    (is (= 1 @stopped) "switch tore down the old connection")
    (cancel!)
    (is (= 2 @stopped) "consumer cancellation tore down the current connection")))

(deftest loading-visible-emits-the-pending-marker-on-each-connect
  (let [room   (atom "general")
        starts (atom [])
        {:keys [seen cancel!]} (consume!
                                (args/follow-args ["x" room args/loading-visible]
                                                  (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= [:flowdom.rx/pending ["x" "general"]] @seen)
        "marker precedes the first answer")
    (is (= [["x" "general"]] @starts)
        "the sentinel is filtered — make-flow never sees it")
    (reset! room "random")
    (is (= [:flowdom.rx/pending ["x" "general"] :flowdom.rx/pending ["x" "random"]] @seen)
        "the switch and the marker are the same event")
    (cancel!)))

(deftest loading-visible-keeps-unresolved-silent
  ;; 'not asked yet' is not 'loading' — the sentinel must not defeat
  ;; the no-wrong-question guarantee
  (let [sel (atom args/unresolved)
        {:keys [seen cancel!]} (consume!
                                (args/follow-args [sel args/loading-visible]
                                                  (fn [vs] (forever vs))))]
    (is (= [] @seen) "nothing emitted while unresolved, marker included")
    (reset! sel "id-1")
    (is (= [:flowdom.rx/pending ["id-1"]] @seen))
    (cancel!)))

(deftest loading-visible-without-refs-marks-the-one-connect
  (let [made (atom [])
        {:keys [seen]} (consume!
                        (args/follow-args [1 args/loading-visible]
                                          (fn [vs] (swap! made conj vs) (m/seed [vs]))))]
    (is (= [[1]] @made) "sentinel filtered on the plain path too")
    (is (= [:flowdom.rx/pending [1]] @seen)
        "the plain path has one connect — it emits the marker first")))

(deftest loading-value-seeds-the-first-connect-only
  (let [room   (atom "general")
        starts (atom [])
        {:keys [seen cancel!]} (consume!
                                (args/follow-args [room (args/loading-value [])]
                                                  (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= [[:flowdom.rx/loading []] ["general"]] @seen)
        "the placeholder precedes the first answer, wrapped — distinguishable")
    (is (= [["general"]] @starts) "the wrapper is filtered — make-flow never sees it")
    (reset! room "random")
    (is (= [[:flowdom.rx/loading []] ["general"] ["random"]] @seen)
        "a refetch does NOT re-emit the placeholder — stale holds")
    (cancel!)))

(deftest loading-value-composes-with-loading-visible
  ;; two different moments: the placeholder precedes the first answer
  ;; ever (preempting the marker), the marker precedes every refetch
  (let [room (atom "general")
        {:keys [seen cancel!]} (consume!
                                (args/follow-args [room
                                                   args/loading-visible
                                                   (args/loading-value :blank)]
                                                  (fn [vs] (forever vs))))]
    (is (= [[:flowdom.rx/loading :blank] ["general"]] @seen)
        "first connect: wrapped placeholder, no marker")
    (reset! room "random")
    (is (= [[:flowdom.rx/loading :blank] ["general"] :flowdom.rx/pending ["random"]] @seen)
        "refetch: marker, no placeholder")
    (cancel!)))

(deftest loading-value-keeps-unresolved-silent
  (let [sel (atom args/unresolved)
        {:keys [seen cancel!]} (consume!
                                (args/follow-args [sel (args/loading-value :empty)]
                                                  (fn [vs] (forever vs))))]
    (is (= [] @seen) "nothing emitted while unresolved, placeholder included")
    (reset! sel "id-1")
    (is (= [[:flowdom.rx/loading :empty] ["id-1"]] @seen))
    (cancel!)))

(deftest equal-values-do-not-restart-or-flash
  ;; = dedup means no reconnect — and with loading-visible, no marker
  ;; either: nothing to wait for, nothing to announce
  (let [room   (atom "general")
        starts (atom [])
        {:keys [seen cancel!]} (consume!
                                (args/follow-args [room args/loading-visible]
                                                  (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= [:flowdom.rx/pending ["general"]] @seen))
    (reset! room "general")
    (is (= 1 (count @starts)))
    (is (= [:flowdom.rx/pending ["general"]] @seen) "no reconnect, no marker")
    (cancel!)))

(deftest flow-arg-switches-the-flow-like-a-watchable
  ;; m/watch is a continuous flow that is ifn but not IWatchable — the
  ;; shape of an unwrapped rx. Followed exactly like a watchable arg.
  (let [room   (atom "general")
        starts (atom [])
        {:keys [seen cancel!]} (consume!
                                (args/follow-args ["x" (m/watch room)]
                                                  (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= [["x" "general"]] @seen) "initial resolution emitted synchronously")
    (reset! room "random")
    (is (= [["x" "general"] ["x" "random"]] @seen)
        "flow emission cancelled the old flow and started a new one")
    (is (= 2 (count @starts)))
    (cancel!)))

(deftest pending-flow-keeps-the-query-silent
  ;; an rx whose dependency has no value yet emits the pending marker;
  ;; like `unresolved`, that must not ask the wrong (initial) question
  (let [sel    (atom :flowdom.rx/pending)
        starts (atom [])
        {:keys [seen cancel!]} (consume!
                                (args/follow-args ["x" (m/watch sel)]
                                                  (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= [] @seen) "nothing emitted while the flow is pending")
    (is (= [] @starts) "make-flow never called — no connection, no wrong question")
    (reset! sel "id-1")
    (is (= [["x" "id-1"]] @seen) "resolution starts the flow")
    (is (= [["x" "id-1"]] @starts))
    (cancel!)))

(deftest flow-and-watchable-args-mix
  (let [a      (atom 1)
        b      (atom 2)
        starts (atom [])
        {:keys [seen cancel!]} (consume!
                                (args/follow-args [(m/watch a) b]
                                                  (fn [vs] (swap! starts conj vs) (forever vs))))]
    (is (= [[1 2]] @seen))
    (reset! a 10)
    (is (= [[1 2] [10 2]] @seen) "flow change re-resolves")
    (reset! b 20)
    (is (= [[1 2] [10 2] [10 20]] @seen) "watchable change re-resolves")
    (cancel!)))

(deftest keyword-and-collection-args-are-data-not-flows
  ;; keywords, symbols and collections are ifn too — the flow? predicate
  ;; must exclude them so they pass through as plain constants
  (let [made (atom [])
        {:keys [seen]} (consume!
                        (args/follow-args [:some/kw 'sym {:a 1} [1 2]]
                                          (fn [vs] (swap! made conj vs) (m/seed [vs]))))]
    (is (= [[:some/kw 'sym {:a 1} [1 2]]] @made)
        "data args pass straight through, once")
    (is (= [[:some/kw 'sym {:a 1} [1 2]]] @seen))))
