(ns flowrpc.stream-test
  "Tests for diff-xf, the SSE stream's :full/:patch reconstruction.
  Lives here because the flowrpc lib has no cljs test build of its own
  yet."
  (:require [cljs.test :refer-macros [deftest is async]]
            [missionary.core :as m]
            [flowrpc.patch :as patch]
            [flowrpc.stream :as stream]))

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
                              (is false (str "flow failed early: " (.-message e))))))]
    {:seen    seen
     :cancel! (fn [] (reset! cancelled? true) (cancel))}))

(deftest nil-values-are-emitted-and-remain-valid-patch-bases
  (let [values [nil {:a 1} nil nil {:a 2} {:a 3}]
        events (into [[:full (first values)]]
                     (map (fn [[a b]] [:patch (patch/diff a b)]))
                     (partition 2 1 values))
        {:keys [seen]} (consume!
                        (m/eduction (stream/diff-xf) (m/seed events)))]
    (is (= values @seen))))

(deftest full-nil-replaces-a-previous-answer
  (let [events [[:full {:a 1}] [:full nil]
                [:patch (patch/diff nil {:a 2})]]
        {:keys [seen]} (consume!
                        (m/eduction (stream/diff-xf) (m/seed events)))]
    (is (= [{:a 1} nil {:a 2}] @seen))))

(deftest full-fallback-between-patches-resets-the-baseline
  (let [a {:items [1 2]}
        b {:items [2 1]}
        c {:items [10 20 30]}
        d {:items [10 21 30]}
        events [[:full a] [:patch (patch/diff a b)]
                [:full c] [:patch (patch/diff c d)]]
        {:keys [seen]} (consume!
                        (m/eduction (stream/diff-xf) (m/seed events)))]
    (is (= [a b c d] @seen))))

(deftest exception-events-fail-the-flow
  ;; diff-xf is the seam: an [:exception data] event throws, which
  ;; fails the eduction — the reader (an rx, an error boundary) sees a
  ;; failed flow instead of a silent console line and a hung UI. The
  ;; events arrive in separate turns, like real SSE events do.
  (async done
         (let [seen (atom [])
               flow (m/eduction (stream/diff-xf)
                                (m/ap (m/amb [:full ["a"]]
                                             (do (m/? (m/sleep 5))
                                                 [:exception {:message "boom"}]))))]
           ((m/reduce (fn [_ v] (swap! seen conj v) nil) nil flow)
            (fn [_] (is false "flow completed instead of failing") (done))
            (fn [e]
              (is (= [["a"]] @seen) "values before the exception emitted")
              (is (= {:message "boom"} (:flowrpc/error (ex-data e)))
                  "the server's payload rides the error")
              (done))))))

(deftest patches-reconstruct-and-bad-patches-do-not-emit
  (let [seen (atom [])
        flow (m/eduction (stream/diff-xf)
                         (m/seed [[:patch [[[0] :+ "early"]]] ;; patch before any :full — dropped
                                  [:full ["a"]]
                                  [:patch [[[1] :+ "b"]]]]))
        _    ((m/reduce (fn [_ v] (swap! seen conj v) nil) nil flow)
              (fn [_] nil) (fn [_] nil))]
    (is (= [["a"] ["a" "b"]] @seen)
        "patch before the first :full is ignored; later patches apply")))
