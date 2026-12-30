(ns arcadedb-jepsen.checker-test
  "Regression tests for the workload checkers. The 'accepts' cases are reduced from CI
   histories the checkers wrongly rejected; the 'rejects' cases pin the faults they must
   still catch."
  (:require [arcadedb-jepsen.elle :as elle]
            [arcadedb-jepsen.register-bookmark :as bookmark]
            [arcadedb-jepsen.set :as set-workload]
            [clojure.test :refer [deftest is testing]]
            [jepsen.checker :as checker]
            [jepsen.history :as h]))

(defn- history
  "Builds a history from [process type f value] tuples, one per millisecond."
  [& ops]
  (h/history (map-indexed (fn [i [process type f value]]
                            {:index i, :time (* i 1000000), :process process
                             :type type, :f f, :value value})
                          ops)))

(defn- check [c hist]
  (checker/check c {:name "checker-test"} hist {}))

;; ---- set ----

(deftest set-checker-test
  (let [c (set-workload/set-checker)]
    (testing "an add acknowledged while the last read was in flight may be missing from it"
      (is (:valid? (check c (history [0 :invoke :add 1]
                                     [0 :ok     :add 1]
                                     [1 :invoke :read nil]
                                     [0 :invoke :add 2]
                                     [0 :ok     :add 2]
                                     [1 :ok     :read #{1}])))))

    (testing "an add acknowledged before the last read was invoked must be visible"
      (let [r (check c (history [0 :invoke :add 1]
                                [0 :ok     :add 1]
                                [1 :invoke :read nil]
                                [1 :ok     :read #{}]))]
        (is (false? (:valid? r)))
        (is (= #{1} (:lost r)))))

    (testing "the latest-invoked read counts, even if an earlier read completes after it"
      (is (= #{1} (:lost (check c (history [1 :invoke :read nil]
                                           [0 :invoke :add 1]
                                           [0 :ok     :add 1]
                                           [2 :invoke :read nil]
                                           [2 :ok     :read #{}]
                                           [1 :ok     :read #{}]))))))

    (testing "a read that never succeeded does not make an add count as lost"
      (is (:valid? (check c (history [1 :invoke :read nil]
                                     [1 :ok     :read #{}]
                                     [0 :invoke :add 1]
                                     [0 :ok     :add 1]
                                     [2 :invoke :read nil]
                                     [2 :info   :read nil])))))

    (testing "a value nobody added is unexpected"
      (is (false? (:valid? (check c (history [1 :invoke :read nil]
                                             [1 :ok     :read #{9}]))))))))

;; ---- register-bookmark ----

(deftest valid-reads-checker-test
  (let [c (bookmark/valid-reads-checker)]
    (testing "a timed-out write or CAS may have landed, so reading its value is legal"
      (is (:valid? (check c (history [0 :invoke :write 4]
                                     [0 :info   :write 4]
                                     [1 :invoke :read nil]
                                     [1 :ok     :read 4]))))
      (is (:valid? (check c (history [0 :invoke :cas [1 7]]
                                     [0 :info   :cas [1 7]]
                                     [1 :invoke :read nil]
                                     [1 :ok     :read 7])))))

    (testing "a value nobody wrote is fabricated"
      (is (false? (:valid? (check c (history [0 :invoke :write 4]
                                             [0 :ok     :write 4]
                                             [1 :invoke :read nil]
                                             [1 :ok     :read 5]))))))

    (testing "the value of a failed CAS was never written"
      (is (false? (:valid? (check c (history [0 :invoke :cas [1 7]]
                                             [0 :fail   :cas [1 7]]
                                             [1 :invoke :read nil]
                                             [1 :ok     :read 7]))))))))

;; ---- elle ----

(defn- elle-check [& ops]
  (check (:checker (elle/workload {})) (apply history ops)))

(deftest elle-checker-test
  (testing "write skew is allowed by ArcadeDB's REPEATABLE_READ (CI run 52667593539)"
    (is (true? (:valid? (elle-check [3 :invoke :txn [[:r 4 nil] [:w 2 1]]]
                                    [1 :invoke :txn [[:w 4 1] [:r 2 nil]]]
                                    [3 :ok     :txn [[:r 4 nil] [:w 2 1]]]
                                    [1 :ok     :txn [[:w 4 1] [:r 2 nil]]])))))

  (testing "G1a: reading a value of an aborted transaction"
    (is (false? (:valid? (elle-check [0 :invoke :txn [[:w 1 1]]]
                                     [0 :fail   :txn [[:w 1 1]]]
                                     [1 :invoke :txn [[:r 1 nil]]]
                                     [1 :ok     :txn [[:r 1 1]]])))))

  (testing "G1b: reading an intermediate value"
    (is (false? (:valid? (elle-check [0 :invoke :txn [[:w 1 1] [:w 1 2]]]
                                     [0 :ok     :txn [[:w 1 1] [:w 1 2]]]
                                     [1 :invoke :txn [[:r 1 nil]]]
                                     [1 :ok     :txn [[:r 1 1]]])))))

  (testing "G1c: two transactions that each read the other's write"
    (is (false? (:valid? (elle-check [0 :invoke :txn [[:w 1 1] [:r 2 nil]]]
                                     [1 :invoke :txn [[:w 2 1] [:r 1 nil]]]
                                     [0 :ok     :txn [[:w 1 1] [:r 2 1]]]
                                     [1 :ok     :txn [[:w 2 1] [:r 1 1]]])))))

  (testing "internal: a transaction that does not see its own write"
    (is (false? (:valid? (elle-check [0 :invoke :txn [[:w 1 1] [:r 1 nil]]]
                                     [0 :ok     :txn [[:w 1 1] [:r 1 nil]]])))))

  (testing "lost update: two transactions read the same version and both overwrite it"
    (is (false? (:valid? (elle-check [0 :invoke :txn [[:w 1 1]]]
                                     [0 :ok     :txn [[:w 1 1]]]
                                     [1 :invoke :txn [[:r 1 nil] [:w 1 2]]]
                                     [2 :invoke :txn [[:r 1 nil] [:w 1 3]]]
                                     [1 :ok     :txn [[:r 1 1] [:w 1 2]]]
                                     [2 :ok     :txn [[:r 1 1] [:w 1 3]]]))))))
