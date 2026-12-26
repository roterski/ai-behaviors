(ns ai-behaviors.rdf.draft-test
  (:require [ai-behaviors.rdf.draft :as draft]
            [clojure.test :refer [deftest is testing]]))

(def ^:private sidecar
  {:page "p" :rev 2 :kind "decisions"
   :questions {"store" {:description "Where?"
                        :options {"edn" {:description "A. EDN" :pick-if "Text diffs matter."}
                                  "sql" {:description "B. SQLite"}}}
               "risk"  {:kind "assumptions" :description "Does it hold?"
                        :options {"yes" {:description "Yes"} "no" {:description "No"}}}
               "later" {:options {"a" {} "b" {}}}
               "gone"  {:options {"a" {} "b" {}}}
               "free"  {:options {"a" {} "b" {}}}}})

(defn- a [v rev] {"value" v "rev" rev "at" "2026-12-11T10:00:00Z"})

(def ^:private answers
  {"store"      (a "edn" 2)
   "risk"       (a "no" 2)
   "risk-note"  (a "Seen it fail twice." 2)
   "risk-confidence" (a "low" 2)
   "store-confidence" (a "medium" 2)
   "condition"  (a "tired" 2)
   "gone"       (a "a" 2)
   "free-note"  (a "Neither: a log file." 2)
   "moot"       (a {"gone" {}} 2)})

(def ^:private ctx {:session "s1" :page "p" :answers answers :sidecars {2 sidecar} :by "Ann" :model "Claude"})

(deftest drafts-one-person-claim-per-chosen-option
  (let [{:keys [entities claims deferred moot for-llm]} (draft/draft ctx)
        by-name (into {} (for [[_ cs] claims c cs] [(:name c) c]))
        chosen  (by-name :s1.p.claim/store.edn)]
    (testing "the chosen option is asserted, stated by the person, with its own confidence and the page's condition"
      (is (= [[:name :s1.p/store] :claim/resolves [:name :s1.p/store.edn] true]
             ((juxt :rdf/subject :rdf/predicate :rdf/object :rdf/asserted) chosen)))
      (is (= [:person "Ann" :medium :tired] ((juxt :claim/origin :claim/by :rating/confidence :claim/condition) chosen)))
      (is (= ["Text diffs matter."] (:claim/basis chosen)) "no note: the option's pick-if"))
    (testing "a lost option is quoted, stated by the LLM, and an alternative to the choice"
      (let [lost (by-name :s1.p.claim/store.sql)]
        (is (not (:rdf/asserted lost)))
        (is (= [:llm "Claude" [:name :s1.p.claim/store.edn]]
               ((juxt :claim/origin :claim/by :claim/alternativeTo) lost)))))
    (testing "a question's own kind wins; its note is the basis; its own confidence wins; lost options link in every kind"
      (let [risk (by-name :s1.p.claim/risk.no)]
        (is (contains? (set (map :name (get claims "assumptions"))) :s1.p.claim/risk.no))
        (is (= [["Seen it fail twice."] :low] ((juxt :claim/basis :rating/confidence) risk)))
        (is (= [:name :s1.p.claim/risk.no] (:claim/alternativeTo (by-name :s1.p.claim/risk.yes))))))
    (testing "questions and options become entities with their descriptions"
      (is (some #{{:name :s1.p/store :description "Where?"}} (get entities "decisions"))))
    (testing "unanswered, moot and note-only questions get no entries, and are reported"
      (is (= ["later"] deferred))
      (is (= ["gone"] moot))
      (is (= [{:question "free" :rev 2 :note "Neither: a log file."}] for-llm))
      (is (not-any? #(re-find #"^(later|gone|free)\." (name %)) (keys by-name))))))

(deftest a-chosen-option-another-answer-rules-out-is-held-back
  (let [d (draft/draft (assoc-in ctx [:answers "moot"] (a {"store=edn" {}} 2)))]
    (is (= [{:question "store" :value "edn"}] (:ruled-out d)))
    (is (not-any? #{:s1.p.claim/store.edn} (for [[_ cs] (:claims d) c cs] (:name c))))))

(deftest an-answer-needs-the-sidecar-of-its-revision
  (is (thrown-with-msg? Exception #"No sidecar for revision 1"
                        (draft/draft (assoc-in ctx [:answers "store"] (a "edn" 1)))))
  (is (thrown-with-msg? Exception #"lacks question store"
                        (draft/draft (assoc ctx :sidecars {2 (update sidecar :questions dissoc "store")
                                                           3 sidecar})))))

(deftest the-llm-only-adds
  (let [d    (draft/draft ctx)
        mine {:name :s1.p.claim/free.log :rdf/subject [:name :s1.p/free] :claim/origin :llm :claim/by "Claude"}
        problems #(map :problem (draft/additions-problems d % "s1.p" "Claude"))]
    (is (empty? (problems {:claims {"decisions" [mine]}})))
    (is (= ["a claim the LLM adds must have :claim/origin :llm"]
           (problems {:claims {"decisions" [(assoc mine :claim/origin :person)]}})))
    (is (= ["names an entry of the draft, which the LLM may not change"]
           (problems {:entities {"decisions" [{:name :s1.p/store.edn :description "x"}]}})))
    (is (= ["names must be in s1.p or under it"]
           (problems {:entities {"decisions" [{:name :other/x}]}})))))

;; ---------------------------------------------------------------- names, answers, confidence, additions: edges

(defn- all-names [{:keys [entities claims]}]
  (for [m [entities claims] [_ es] m e es] (:name e)))

(defn- run-draft [sidecars answers]
  (draft/draft {:session "s" :page "p" :answers answers :sidecars sidecars :by "Ann" :model "M"}))

(def ^:private person-claim
  {:name :s.p.claim/q.y :rdf/subject [:name :s.p/q] :rdf/predicate :claim/resolves :rdf/object [:name :s.p/q.y]
   :rdf/asserted true :claim/by "Ann" :claim/origin :person :claim/at #inst "2026-12-11" :claim/basis ["x"]})

(def ^:private llm-claim (assoc person-claim :name :s.p.claim/q.z :claim/by "M" :claim/origin :llm))

(defn- problems [additions] (map :problem (draft/additions-problems {} additions "s.p" "M")))

(deftest ids-that-map-to-one-name-are-refused
  (testing "option values of one question"
    (doseq [[v1 v2] [["a b" "a-b"] ["a.b" "a-b"] ["café" "caf!"]]]
      (is (thrown-with-msg? Exception #"map to one name"
                            (run-draft {1 {:rev 1 :kind "decisions" :questions {"q" {:options {v1 {} v2 {}}}}}}
                                       {"q" (a v1 1)}))
          (str v1 " vs " v2))))
  (testing "question IDs"
    (is (thrown-with-msg? Exception #"map to one name"
                          (run-draft {1 {:rev 1 :kind "decisions"
                                         :questions {"own bb" {:options {"x" {}}} "own-bb" {:options {"x" {}}}}}}
                                     {"own-bb" (a "x" 1)}))))
  (testing "the same value in two questions is two names"
    (let [d (run-draft {1 {:rev 1 :kind "decisions" :questions {"q" {:options {"x" {}}} "r" {:options {"x" {}}}}}}
                       {"q" (a "x" 1) "r" (a "x" 1)})]
      (is (apply distinct? (all-names d))))))

(deftest answers-the-latest-sidecar-lacks-are-unlisted
  (testing "a question the sidecar forgot"
    (let [d (run-draft {1 {:rev 1 :kind "decisions" :questions {"q" {:options {"x" {}}}}}}
                       {"q" (a "x" 1) "orphan" (a "y" 1) "lone-note" (a "Why?" 1)})]
      (is (= [{:question "lone" :note "Why?"} {:question "orphan" :value "y"}] (:unlisted d)))
      (is (not-any? #(re-find #"orphan|lone" (str %)) (all-names d)) "unlisted answers aren't recorded")))
  (testing "a question a later revision removed"
    (let [d (run-draft {1 {:rev 1 :kind "decisions" :questions {"q" {:options {"x" {}}} "old" {:options {"y" {}}}}}
                        2 {:rev 2 :kind "decisions" :questions {"q" {:options {"x" {}}}}}}
                       {"q" (a "x" 2) "old" (a "y" 1)})]
      (is (= [{:question "old" :value "y"}] (:unlisted d)))))
  (testing "page controls, notes, hunk answers and cleared answers aren't unlisted questions"
    (let [d (run-draft {1 {:rev 1 :kind "decisions" :questions {"q" {:options {"x" {}}}}}}
                       {"q" (a "x" 1) "status" (a "done" 1) "notes" (a "n" 1)
                        "condition" (a "tired" 1) "condition-text" (a "t" 1) "q-confidence" (a "high" 1)
                        "diff.3fa9" (a "accept" 1) "diff.3fa9-note" (a "ok" 1) "gone" (a nil 1)
                        "moot" (a {} 1) "sources" (a {} 1) "hunks" (a {"diff" {"3fa9" {"file" "x.clj"}}} 1) "asks" (a [] 1)})]
      (is (= [] (:unlisted d))))))

(deftest confidence-is-each-questions-own
  (let [sc {1 {:rev 1 :kind "decisions" :questions {"q" {:options {"x" {}}}}}}]
    (testing "a blank one records none, whatever a page-wide confidence says"
      (let [d (run-draft sc {"q" (a "x" 1) "q-confidence" (a "" 1) "confidence" (a "medium" 1)})]
        (is (not (contains? (first (get-in d [:claims "decisions"])) :rating/confidence)))
        (testing "and a page-wide confidence is an ordinary answer: unlisted here"
          (is (= [{:question "confidence" :value "medium"}] (:unlisted d))))))
    (testing "\"confidence\" can be a question"
      (let [d (run-draft {1 {:rev 1 :kind "decisions" :questions {"confidence" {:options {"x" {}}}}}} {"confidence" (a "x" 1)})]
        (is (= [:s.p.claim/confidence.x] (map :name (filter :rdf/asserted (get-in d [:claims "decisions"])))))))))

(deftest boundary-answer-values
  (let [sc  {1 {:rev 1 :kind "decisions" :questions {"q" {:options {"x" {}}}}}}
        run #(run-draft sc %)]
    (testing "zero answers: everything deferred, nothing drafted"
      (is (= ["q"] (:deferred (run {}))))
      (is (empty? (all-names (run {})))))
    (testing "a checkbox false is an answer (#html): not deferred"
      (is (not= ["q"] (:deferred (run {"q" (a false 1)})))))
    (testing "a whitespace-only value and note are unanswered"
      (is (= ["q"] (:deferred (run {"q" (a "  " 1) "q-note" (a "\n" 1)})))))
    (testing "a cleared value (null) with a rev is unanswered"
      (is (= ["q"] (:deferred (run {"q" (a nil 1)})))))))

(deftest misfiled-items-are-refused
  (is (some #{"a claim (it has :rdf/subject) under :entities"} (problems {:entities {"decisions" [person-claim]}})))
  (is (some #{"a claim the LLM adds must have :claim/origin :llm"} (problems {:entities {"decisions" [person-claim]}})))
  (is (= ["under :claims but not a claim (no :rdf/subject)"] (problems {:claims {"decisions" [{:name :s.p/x}]}}))))

(deftest additions-stay-in-their-pages-names
  (is (seq (problems {:entities {"decisions" [{:name :s.pq/x}]}})) "page pq's namespace isn't under s.p")
  (is (empty? (problems {:entities {"decisions" [{:name :s.p/x} {:name :s.p.more/y}]}}))))

(deftest an-llm-claim-is-signed-by-the-drafts-model
  (is (empty? (problems {:claims {"decisions" [llm-claim]}})))
  (is (= ["a claim the LLM adds must have :claim/by \"M\""]
         (problems {:claims {"decisions" [(assoc llm-claim :claim/by "Ann")]}}))))

(deftest a-question-id-ending-in-note-isnt-taken-for-a-note
  (testing "question `release-note` is listed and answered: nothing is unlisted"
    (let [d (run-draft {1 {:rev 1 :kind "decisions" :questions {"release-note" {:options {"x" {}}}
                                                                "min-confidence" {:options {"low" {}}}}}}
                       {"release-note" (a "x" 1) "min-confidence" (a "low" 1)})]
      (is (= [] (:unlisted d)))
      (is (= 2 (count (filter :rdf/asserted (get-in d [:claims "decisions"]))))
          "both questions recorded, neither read as a note or a confidence"))))

(deftest a-collision-fixed-in-a-later-revision-no-longer-blocks
  (testing "revision 1 had colliding options, revision 2 renamed them; the page was answered on revision 2"
    (let [bad  {:rev 1 :kind "decisions" :questions {"q" {:options {"a b" {} "a-b" {}}}}}
          good {:rev 2 :kind "decisions" :questions {"q" {:options {"ab" {} "a-b" {}}}}}]
      (is (seq (:claims (run-draft {1 bad 2 good} {"q" (a "ab" 2)})))))))

(deftest record-llm-cant-take-a-pages-names
  (testing "record-llm writes under <s>.llm; a page's names are its draft's to write"
    (let [prefix (draft/prefix "s" "llm")]
      (is (seq (draft/additions-problems {} {:entities {"decisions" [{:name :s.p/q.x}]}} prefix "M")))
      (is (empty? (draft/additions-problems {} {:entities {"decisions" [{:name :s.llm/q}]}} prefix "M"))))))

;; ---------------------------------------------------------------- proposals: the LLM's recorded claims and ratings

(def ^:private proposed
  {:s.llm.claim/q.x  {:name :s.llm.claim/q.x :triple [:s.llm/q :claim/resolves :s.llm/q.x]
                      :annotations {:claim/origin :llm :claim/by "M"}}
   :s.llm.rating/q.x {:name :s.llm.rating/q.x :triple [:s.llm.claim/q.x :rating/essentiality :essentiality/essential]
                      :annotations {:claim/origin :llm :claim/by "M" :rating/confidence :medium}}
   :s.p.claim/d.x    {:name :s.p.claim/d.x :triple [:s.p/d :claim/resolves :s.p/d.x]
                      :annotations {:claim/origin :person :claim/by "Ann"}}})

(def ^:private proposing
  {:page "p" :rev 1 :kind "decisions"
   :questions {"d" {:options {"x" {} "y" {}}}}
   :proposals {"c" {:store "decisions" :name :s.llm.claim/q.x}
               "r" {:store "decisions" :name :s.llm.rating/q.x}}})

(defn- propose [answers & {:as more}]
  (draft/draft (merge {:session "s" :page "p" :answers answers :sidecars {1 proposing} :by "Ann" :model "M"
                       :proposed proposed :known {"decisions" #{:essentiality/essential}}}
                      more)))

(defn- claims-of [d] (into {} (map (juxt :name identity)) (get-in d [:claims "decisions"])))

(deftest a-confirmed-proposal-is-the-persons-confirmation-on-its-triple
  (let [d (propose {"c" (a "confirm" 1) "r" (a "essentiality/essential" 1) "r-confidence" (a "high" 1)})
        {c :s.llm.claim/q.x.confirmed-by-Ann r :s.llm.rating/q.x.confirmed-by-Ann} (claims-of d)]
    (is (= {:rdf/subject [:name :s.llm/q] :rdf/predicate :claim/resolves :rdf/object [:name :s.llm/q.x]
            :rdf/asserted true :claim/by "Ann" :claim/origin :person :claim/evidence ["html-channel s/p@1"]}
           (select-keys c [:rdf/subject :rdf/predicate :rdf/object :rdf/asserted :claim/by :claim/origin :claim/evidence])))
    (testing "a rating's confirmation takes the person's confidence, not the LLM's"
      (is (= :high (:rating/confidence r)))
      (is (= [:name :essentiality/essential] (:rdf/object r))))
    (is (empty? (get-in d [:entities "decisions"])))))

(deftest a-rating-proposal-needs-a-confidence
  (is (thrown-with-msg? Exception #"no confidence" (propose {"r" (a "essentiality/essential" 1)})))
  (testing "a page-wide one doesn't serve, and the refusal names the question's"
    (is (thrown-with-msg? Exception #"r-confidence" (propose {"r" (a "essentiality/essential" 1) "confidence" (a "low" 1)}))))
  (testing "the question's own serves"
    (is (= :low (:rating/confidence (first (get-in (propose {"r" (a "essentiality/essential" 1) "r-confidence" (a "low" 1)})
                                                   [:claims "decisions"])))))))

(deftest an-impact-rating-takes-its-reason-from-its-note
  (let [impact  {:name :s.llm.rating/q.i :triple [:s.llm.claim/q.x :rating/impact :impact/impactful]
                 :annotations {:claim/origin :llm :claim/by "M" :rating/confidence :medium :rating/reason "Many callers."}}
        sc      (assoc-in proposing [:proposals "i"] {:store "decisions" :name :s.llm.rating/q.i})
        rate    (fn [answers] (propose answers :sidecars {1 sc} :proposed (assoc proposed :s.llm.rating/q.i impact)
                                       :known {"decisions" #{:impact/impactful}}))]
    (testing "confirming the proposed value: the note is the person's reason and basis, not the LLM's reason"
      (let [r (:s.llm.rating/q.i.confirmed-by-Ann
               (claims-of (rate {"i" (a "impact/impactful" 1) "i-confidence" (a "high" 1) "i-note" (a "The engine reads it." 1)})))]
        (is (= ["The engine reads it." ["The engine reads it."]] ((juxt :rating/reason :claim/basis) r)))))
    (testing "rating the other value: the same"
      (let [r (:s.llm.rating/q.i.rated-by-Ann
               (claims-of (rate {"i" (a "impact/meaningless" 1) "i-confidence" (a "low" 1) "i-note" (a "Nothing uses it yet." 1)})))]
        (is (= "Nothing uses it yet." (:rating/reason r)))))
    (testing "a blank note is refused, naming the question's note"
      (is (thrown-with-msg? Exception #"no reason: write it in i-note"
                            (rate {"i" (a "impact/impactful" 1) "i-confidence" (a "high" 1)})))
      (is (thrown-with-msg? Exception #"no reason"
                            (rate {"i" (a "impact/impactful" 1) "i-confidence" (a "high" 1) "i-note" (a "  " 1)}))))
    (testing "another axis needs no reason, and gets none"
      (is (not (contains? (:s.llm.rating/q.x.confirmed-by-Ann
                           (claims-of (propose {"r" (a "essentiality/essential" 1) "r-confidence" (a "high" 1)})))
                          :rating/reason))))))

(deftest the-other-value-is-the-persons-own-rating
  (let [d (propose {"r" (a "essentiality/accidental" 1) "r-note" (a "It can go." 1) "r-confidence" (a "medium" 1)})
        r (:s.llm.rating/q.x.rated-by-Ann (claims-of d))]
    (is (= [:name :s.llm.claim/q.x] (:rdf/subject r)))
    (is (= [:name :essentiality/accidental] (:rdf/object r)))
    (is (= ["It can go."] (:claim/basis r)))
    (testing "a value the store hasn't is defined with it; one it has isn't"
      (is (= [{:name :essentiality/accidental}] (get-in d [:entities "decisions"])))
      (is (empty? (get-in (propose {"r" (a "essentiality/accidental" 1) "r-confidence" (a "medium" 1)}
                                   :known {"decisions" #{:essentiality/accidental}})
                          [:entities "decisions"]))))))

(deftest a-rejected-proposal-is-the-persons-quoted-rejection
  (let [r (:s.llm.claim/q.x.rejected-by-Ann (claims-of (propose {"c" (a "reject" 1)})))]
    (is (true? (:claim/rejected r)))
    (is (not (contains? r :rdf/asserted)))
    (is (= :person (:claim/origin r)))))

(deftest a-proposal-takes-only-its-own-answers
  (doseq [[id v] [["c" "essentiality/essential"] ["r" "confirm"] ["r" "reject"] ["r" "held/held"] ["c" "maybe"]]]
    (is (thrown-with-msg? Exception #"can't take" (propose {id (a v 1) (str id "-confidence") (a "high" 1)})) (str id "=" v))))

(deftest a-proposal-must-be-the-llms-and-in-its-store
  (is (thrown-with-msg? Exception #"hasn't"
                        (draft/draft {:session "s" :page "p" :answers {"c" (a "confirm" 1)} :by "Ann" :model "M"
                                      :sidecars {1 (assoc-in proposing [:proposals "c" :name] :s.llm.claim/gone)}
                                      :proposed proposed})))
  (is (thrown-with-msg? Exception #"isn't the LLM's"
                        (draft/draft {:session "s" :page "p" :answers {"c" (a "confirm" 1)} :by "Ann" :model "M"
                                      :sidecars {1 (assoc-in proposing [:proposals "c" :name] :s.p.claim/d.x)}
                                      :proposed proposed}))))

(deftest an-unanswered-proposal-writes-nothing
  (let [d (propose {"r-note" (a "Ask me later." 1)})]
    (is (= ["c" "d"] (sort (:deferred d))))
    (is (= [{:proposal "r" :rev 1 :note "Ask me later."}] (:for-llm d)))
    (is (empty? (:claims d)))))

(deftest an-id-cant-be-both-a-question-and-a-proposal
  (is (thrown-with-msg? Exception #"both a question and a proposal"
                        (propose {"d" (a "x" 1)} :sidecars {1 (assoc-in proposing [:proposals "d"] {:store "decisions" :name :s.llm.claim/q.x})}))))

(deftest a-blank-model-adds-nothing
  (is (some #(re-find #"no model" %) (map :problem (draft/additions-problems {} {:claims {"decisions" [(assoc llm-claim :claim/by "")]}} "s.p" "")))))

(deftest a-ratings-value-is-the-one-bare-name-the-llm-may-add
  (let [rating {:name :s.p.rating/q.z :rdf/subject [:name :s.p.claim/q.z] :rdf/predicate :rating/essentiality
                :rdf/object [:name :essentiality/essential] :claim/by "M" :claim/origin :llm}]
    (is (empty? (problems {:entities {"decisions" [{:name :essentiality/essential}]} :claims {"decisions" [rating]}})))
    (testing "not with attributes, not another axis's value, not without the rating"
      (is (seq (problems {:entities {"decisions" [{:name :essentiality/essential :description "x"}]} :claims {"decisions" [rating]}})))
      (is (seq (problems {:entities {"decisions" [{:name :held/held}]} :claims {"decisions" [rating]}})))
      (is (seq (problems {:entities {"decisions" [{:name :essentiality/essential}]}}))))))

(defn- llm-reifier [n triple] {:name n :triple triple :annotations {:claim/origin :llm :claim/by "M"}})

(def ^:private two-claims-rated
  {:s.llm.rating/a (llm-reifier :s.llm.rating/a [:s.llm.claim/a :rating/essentiality :essentiality/essential])
   :s.llm.rating/b (llm-reifier :s.llm.rating/b [:s.llm.claim/b :rating/essentiality :essentiality/essential])})

(deftest two-ratings-given-one-new-value-define-it-once
  (let [d (draft/draft {:session "s" :page "p" :by "Ann" :model "M"
                        :sidecars {1 {:rev 1 :kind "decisions"
                                      :proposals {"a" {:store "decisions" :name :s.llm.rating/a}
                                                  "b" {:store "decisions" :name :s.llm.rating/b}}}}
                        :answers {"a" (a "essentiality/accidental" 1) "b" (a "essentiality/accidental" 1) "a-confidence" (a "high" 1) "b-confidence" (a "high" 1)}
                        :proposed two-claims-rated :known {"decisions" #{:essentiality/essential}}})]
    (is (= [{:name :essentiality/accidental}] (get-in d [:entities "decisions"]))
        "a value two answers give is defined once")))

(deftest a-blank-confirmer-is-refused
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?i)by"
                        (draft/confirmation {:name :s.llm.claim/x :triple [:a :claim/resolves :b]} {:by "" :basis "x"}))
      "a person's statement names the person"))

(deftest a-draft-names-a-person
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"names no person" (draft/draft (assoc ctx :by " ")))))

;; ---------------------------------------------------------------- re-rating: a person's second answer

(defn- anns-act [n triple & {:as more}]
  {:name n :triple triple :annotations (merge {:claim/origin :person :claim/by "Ann"} more)})

(def ^:private rated-accidental
  (assoc proposed :s.llm.rating/q.x.rated-by-Ann
         (anns-act :s.llm.rating/q.x.rated-by-Ann [:s.llm.claim/q.x :rating/essentiality :essentiality/accidental])))

(deftest a-new-value-withdraws-the-persons-earlier-rating
  (let [d (propose {"r" (a "essentiality/essential" 1) "r-confidence" (a "high" 1)}
                   :proposed rated-accidental :asserting #{:s.llm.rating/q.x.rated-by-Ann}
                   :known {"decisions" #{:essentiality/essential :essentiality/accidental :s.llm.rating/q.x.rated-by-Ann}})
        cs (claims-of d)]
    (is (= {:name :s.llm.rating/q.x.rated-by-Ann :rdf/asserted false} (cs :s.llm.rating/q.x.rated-by-Ann)))
    (is (true? (:rdf/asserted (cs :s.llm.rating/q.x.confirmed-by-Ann))))
    (is (= [:s.llm.rating/q.x.rated-by-Ann] (:updates d)))
    (is (= [] (:already d)))))

(deftest returning-to-an-earlier-answer-restates-it-under-its-name
  (let [both (assoc rated-accidental :s.llm.rating/q.x.confirmed-by-Ann
                    (anns-act :s.llm.rating/q.x.confirmed-by-Ann [:s.llm.claim/q.x :rating/essentiality :essentiality/essential]))
        d    (propose {"r" (a "essentiality/accidental" 1) "r-confidence" (a "low" 1)}
                      :proposed both :asserting #{:s.llm.rating/q.x.confirmed-by-Ann}
                      :known {"decisions" #{:essentiality/essential :essentiality/accidental}})
        cs   (claims-of d)]
    (is (= false (:rdf/asserted (cs :s.llm.rating/q.x.confirmed-by-Ann))))
    (is (true? (:rdf/asserted (cs :s.llm.rating/q.x.rated-by-Ann))))
    (is (= #{:s.llm.rating/q.x.confirmed-by-Ann :s.llm.rating/q.x.rated-by-Ann} (set (:updates d))))))

(deftest the-same-answer-again-writes-nothing
  (let [d (propose {"r" (a "essentiality/accidental" 1) "r-confidence" (a "low" 1)}
                   :proposed rated-accidental :asserting #{:s.llm.rating/q.x.rated-by-Ann})]
    (is (= [:s.llm.rating/q.x.rated-by-Ann] (:already d)))
    (is (empty? (get-in d [:claims "decisions"])))))

(deftest rejecting-what-the-person-confirmed-withdraws-the-confirmation
  (let [conf (anns-act :s.llm.claim/q.x.confirmed-by-Ann [:s.llm/q :claim/resolves :s.llm/q.x])
        d    (propose {"c" (a "reject" 1)} :proposed (assoc proposed (:name conf) conf) :asserting #{(:name conf)})
        cs   (claims-of d)]
    (is (= false (:rdf/asserted (cs :s.llm.claim/q.x.confirmed-by-Ann))))
    (is (true? (:claim/rejected (cs :s.llm.claim/q.x.rejected-by-Ann)))))
  (testing "and confirming after a rejection un-rejects it"
    (let [rej (anns-act :s.llm.claim/q.x.rejected-by-Ann [:s.llm/q :claim/resolves :s.llm/q.x] :claim/rejected true)
          cs  (claims-of (propose {"c" (a "confirm" 1)} :proposed (assoc proposed (:name rej) rej)))]
      (is (= {:name :s.llm.claim/q.x.rejected-by-Ann :claim/rejected false} (cs :s.llm.claim/q.x.rejected-by-Ann))))))

(deftest another-persons-acts-are-left-alone
  (let [bobs (assoc proposed :s.llm.rating/q.x.rated-by-Bob
                    (assoc-in (anns-act :s.llm.rating/q.x.rated-by-Bob [:s.llm.claim/q.x :rating/essentiality :essentiality/accidental])
                              [:annotations :claim/by] "Bob"))
        d    (propose {"r" (a "essentiality/essential" 1) "r-confidence" (a "high" 1)}
                      :proposed bobs :asserting #{:s.llm.rating/q.x.rated-by-Bob})]
    (is (= [:s.llm.rating/q.x.confirmed-by-Ann] (map :name (get-in d [:claims "decisions"]))))))

(deftest one-page-cant-leave-two-contrary-answers-standing
  (let [llm (fn [n v] {:name n :triple [:s.llm.claim/q.x :rating/essentiality v] :annotations {:claim/origin :llm :claim/by "M"}})
        run #(draft/draft {:session "s" :page "p" :by "Ann" :model "M"
                           :sidecars {1 {:rev 1 :kind "decisions" :proposals {"r1" {:store "decisions" :name :s.llm.rating/e}
                                                                              "r2" {:store "decisions" :name :s.llm.rating/a}}}}
                           :answers (merge {"r1-confidence" (a "high" 1) "r2-confidence" (a "high" 1)} %)
                           :proposed {:s.llm.rating/e (llm :s.llm.rating/e :essentiality/essential)
                                      :s.llm.rating/a (llm :s.llm.rating/a :essentiality/accidental)}
                           :known {"decisions" #{:essentiality/essential :essentiality/accidental}}})]
    (testing "confirming essential and accidental on one axis is refused, naming both proposals"
      (is (thrown-with-msg? Exception #"r1 and r2"
                            (run {"r1" (a "essentiality/essential" 1) "r2" (a "essentiality/accidental" 1)}))))
    (testing "answering both alike is two acts too: one rating per rater and axis"
      (is (thrown-with-msg? Exception #"r1 and r2"
                            (run {"r1" (a "essentiality/essential" 1) "r2" (a "essentiality/essential" 1)}))))
    (testing "one of them answered is fine"
      (is (= 1 (count (filter :rdf/asserted (get-in (run {"r1" (a "essentiality/essential" 1)}) [:claims "decisions"]))))))))

(def ^:private finding
  {:rev 1 :kind "decisions"
   :questions {"f" {:description "The draft crashes on X"
                    :bug {:description "Crash on X" :symptom "NPE in draft" :affects {"draft" "draft.clj"}
                          :reproduced-on ["a-test"]}
                    :options {"fix"  {:description "Fix it"}
                              "work" {:description "Work around: avoid X" :bug :workaround}
                              "open" {:description "Leave open" :bug :open}}}}})

(deftest leave-open-records-the-question-and-the-bug-in-bugs
  (let [d (run-draft {1 finding} {"f" (a "open" 1) "f-confidence" (a "low" 1)})
        es (into {} (map (juxt :name identity)) (get-in d [:entities "bugs"]))
        cs (into {} (map (juxt :name identity)) (get-in d [:claims "bugs"]))]
    (is (= ["bugs"] (keys (:claims d))) "the question and the bug, one store")
    (is (= {:name :s.p.bug/f :description "Crash on X" :bug/symptom "NPE in draft"} (es :s.p.bug/f)))
    (is (= {:name :s.component/draft :description "draft.clj"} (es :s.component/draft)))
    (let [r (cs :s.p.claim/f.affects.draft)]
      (is (= [[:name :s.p.bug/f] :bug/affects [:name :s.component/draft] true]
             ((juxt :rdf/subject :rdf/predicate :rdf/object :rdf/asserted) r)))
      (is (= [:person "Ann" :low ["a-test"]] ((juxt :claim/origin :claim/by :rating/confidence :observed/reproducedOn) r))))
    (is (cs :s.p.claim/f.open) "the pick itself, as today")))

(deftest work-around-records-a-decision-and-the-bug-with-its-workaround
  (let [d (run-draft {1 finding} {"f" (a "work" 1)})]
    (is (= #{"bugs" "decisions"} (set (keys (:claims d)))))
    (is (some #(= :s.p.claim/f.work (:name %)) (get-in d [:claims "decisions"])) "the pick is a decision")
    (is (= ["Work around: avoid X"] (:bug/workaround (first (filter #(= :s.p.bug/f (:name %)) (get-in d [:entities "bugs"]))))))))

(deftest a-fix-records-the-decision-only
  (let [d (run-draft {1 finding} {"f" (a "fix" 1)})]
    (is (= ["decisions"] (keys (:claims d))))
    (is (= ["decisions"] (keys (:entities d))))))

(deftest a-known-component-isnt-defined-again
  (let [d (draft/draft {:session "s" :page "p" :by "Ann" :model "M" :sidecars {1 finding}
                        :answers {"f" (a "open" 1)} :known {"bugs" #{:s.component/draft}}})]
    (is (not-any? #(= :s.component/draft (:name %)) (get-in d [:entities "bugs"])))))

(def ^:private closing
  {:rev 1 :kind "decisions"
   :questions {"c" {:description "Bug f: fixed?" :fixes :s.q.bug/f
                    :options {"fixed" {:description "Fixed: guarded X" :bug :fixed} "not-yet" {:description "Not yet"}}}}})

(deftest fixed-closes-a-recorded-bug
  (let [d (draft/draft {:session "s" :page "p" :by "Ann" :model "M" :sidecars {1 closing}
                        :answers {"c" (a "fixed" 1)}
                        :known {"bugs" #{:s.q.bug/f :s.q.claim/f.affects.draft}}
                        :affecting {:s.q.bug/f {:s.q.claim/f.affects.draft "Ann"}}})]
    (is (some #{{:name :s.q.claim/f.affects.draft :rdf/asserted false}} (get-in d [:claims "bugs"])))
    (is (some #{{:name :s.q.bug/f :bug/fix "Fixed: guarded X"}} (get-in d [:entities "bugs"])))
    (is (= #{:s.q.bug/f :s.q.claim/f.affects.draft} (set (:updates d))))
    (testing "an unknown bug is refused, naming it"
      (is (thrown-with-msg? Exception #"s\.q\.bug/f"
                            (draft/draft {:session "s" :page "p" :by "Ann" :model "M" :sidecars {1 closing}
                                          :answers {"c" (a "fixed" 1)}}))))
    (testing "Not yet records no closing"
      (is (nil? (get-in (draft/draft {:session "s" :page "p" :by "Ann" :model "M" :sidecars {1 closing}
                                      :answers {"c" (a "not-yet" 1)} :known {"bugs" #{:s.q.bug/f}}})
                        [:entities "bugs"]))))))

(deftest bug-marks-a-question-cant-take-are-refused
  (doseq [[why sc] [["has :affects {}" (assoc-in finding [:questions "f" :bug :affects] {})]
                    ["needs the question's :bug" (update-in finding [:questions "f"] dissoc :bug)]
                    ["needs the question's :fixes" (update-in closing [:questions "c"] dissoc :fixes)]
                    ["isn't :open" (assoc-in finding [:questions "f" :options "open" :bug] :closed)]]]
    (is (thrown-with-msg? Exception (re-pattern (java.util.regex.Pattern/quote why))
                          (run-draft {1 sc} {"f" (a "fix" 1) "c" (a "not-yet" 1)}))
        why)))

(defn- a1 [v] (a v 1))

(deftest the-contrary-refusal-doesnt-advise-what-it-refuses
  (let [llm (fn [n v] {:name n :triple [:s.llm.claim/q.x :rating/essentiality v] :annotations {:claim/origin :llm :claim/by "M"}})
        e   (try (draft/draft {:session "s" :page "p" :by "Ann" :model "M"
                               :sidecars {1 {:rev 1 :kind "decisions" :proposals {"r1" {:store "decisions" :name :s.llm.rating/e}
                                                                                  "r2" {:store "decisions" :name :s.llm.rating/a}}}}
                               :answers {"r1" (a1 "essentiality/essential") "r2" (a1 "essentiality/essential")
                                         "r1-confidence" (a1 "high") "r2-confidence" (a1 "high")}
                               :proposed {:s.llm.rating/e (llm :s.llm.rating/e :essentiality/essential)
                                          :s.llm.rating/a (llm :s.llm.rating/a :essentiality/accidental)}
                               :known {"decisions" #{:essentiality/essential :essentiality/accidental}}})
                 nil
                 (catch Exception e (ex-message e)))]
    (is (not (and e (re-find #"alike" e)))
        (str "answering both alike is refused, yet the refusal says to answer both alike: " e))))

;; ---------------------------------------------------------------- malformed bugs, and closing only what's yours

(defn- with-bug [bug]
  {:rev 1 :kind "decisions"
   :questions {"f" {:description "X" :bug bug
                    :options {"fix" {:description "Fix"} "open" {:description "Leave open" :bug :open}}}}})

(defn- draft-1 [sc answer & [ctx]]
  (draft/draft (merge {:session "s" :page "p" :by "Ann" :model "M" :sidecars {1 sc} :answers answer} ctx)))

(deftest a-malformed-bug-is-refused-naming-the-question-and-field
  (doseq [[why bug] [[#":affects" {:affects ["draft"]}]
                     [#":affects" {:affects {"draft" :d}}]
                     [#":reproduced-on" {:affects {"draft" "d"} :reproduced-on "a-test"}]
                     [#"draft\.clj.*draft-clj|draft-clj.*draft\.clj" {:affects {"draft.clj" "a" "draft-clj" "b"}}]]]
    (is (thrown-with-msg? Exception (re-pattern (str "Question f.*" why))
                          (draft-1 (with-bug bug) {"f" (a "open" 1)}))
        (pr-str bug))))

(deftest fixes-must-name-a-bug
  (is (thrown-with-msg? Exception #"isn't a bug's name"
                        (draft-1 (assoc-in closing [:questions "c" :fixes] :s.component/draft) {"c" (a "fixed" 1)}
                                 {:known {"bugs" #{:s.component/draft :s.q.bug/f}}}))))

(deftest fixed-withdraws-only-your-own-claims-and-says-which-stay
  (let [d (draft-1 closing {"c" (a "fixed" 1)}
                   {:known {"bugs" #{:s.q.bug/f}}
                    :affecting {:s.q.bug/f {:s.q.claim/f.affects.draft "Ann" :s.r.claim/g.affects.draft "Bob"}}})]
    (is (some #{{:name :s.q.claim/f.affects.draft :rdf/asserted false}} (get-in d [:claims "bugs"])))
    (is (not-any? #(= :s.r.claim/g.affects.draft (:name %)) (get-in d [:claims "bugs"])))
    (is (= [{:bug :s.q.bug/f :claim :s.r.claim/g.affects.draft :by "Bob"}] (:still-affecting d)))))

(deftest closing-a-bug-you-closed-writes-nothing-and-says-so
  (doseq [affecting [{} {:s.q.bug/f {:s.r.claim/g.affects.draft "Bob"}}]]
    (let [d (draft-1 closing {"c" (a "fixed" 1)} {:known {"bugs" #{:s.q.bug/f}} :affecting affecting})]
      (is (= [:s.q.bug/f] (:already d)))
      (is (empty? (get-in d [:entities "bugs"])))
      (is (empty? (get-in d [:claims "bugs"]))))))

(deftest the-fix-waits-until-no-ones-affects-claim-is-left
  (let [ctx {:known {"bugs" #{:s.q.bug/f}}}
        fixes #(vec (for [e (get-in % [:entities "bugs"]) :when (contains? e :bug/fix)] e))]
    (is (empty? (fixes (draft-1 closing {"c" (a "fixed" 1)}
                                (assoc ctx :affecting {:s.q.bug/f {:s.q.claim/f.affects.draft "Ann" :s.r.claim/g.affects.draft "Bob"}}))))
        "Bob's claim stays, so the bug isn't fixed yet")
    (is (= [{:name :s.q.bug/f :bug/fix "Fixed: guarded X"}]
           (fixes (draft-1 closing {"c" (a "fixed" 1)} (assoc ctx :affecting {:s.q.bug/f {:s.q.claim/f.affects.draft "Ann"}}))))
        "Ann's claim was the last")))

;; ---------------------------------------------------------------- a finding that is a recorded bug

(def ^:private again
  (with-bug {:recorded :s.q.bug/f :affects {"draft" "draft.clj" "cli" "cli.clj"} :reproduced-on ["t2"]}))

(deftest a-finding-naming-a-recorded-bug-adds-to-it
  (let [d (draft-1 (assoc-in again [:questions "f" :options "work"] {:description "Work around: avoid X" :bug :workaround})
                   {"f" (a "work" 1)}
                   {:known {"bugs" #{:s.q.bug/f :s.component/draft}}})]
    (is (= [{:name :s.q.bug/f :bug/workaround ["Work around: avoid X"]} {:name :s.component/cli :description "cli.clj"}]
           (get-in d [:entities "bugs"]))
        "no new bug, its workaround added, only the unknown component defined")
    (is (= #{[:s.p.claim/f.affects.cli :s.component/cli] [:s.p.claim/f.affects.draft :s.component/draft]}
           (set (for [c (get-in d [:claims "bugs"]) :when (= [:name :s.q.bug/f] (:rdf/subject c))]
                  [(:name c) (second (:rdf/object c))]))))
    (is (some #{:s.q.bug/f} (:updates d)))))

(deftest leaving-a-fixed-bug-open-again-retracts-its-fix
  (let [d (draft-1 again {"f" (a "open" 1)}
                   {:known {"bugs" #{:s.q.bug/f :s.component/draft :s.component/cli}} :fix-of {:s.q.bug/f #{"Fixed: guarded"}}})]
    (is (some #{[:db/retract [:name :s.q.bug/f] :bug/fix "Fixed: guarded"]} (get-in d [:claims "bugs"])))
    (is (empty? (filter #(= :s.q.bug/f (:name %)) (get-in d [:entities "bugs"]))) "Leave open adds no attribute to it")))

(deftest a-recorded-bug-must-be-a-bug-the-store-has-without-its-own-description
  (is (thrown-with-msg? Exception #"Question f.*names the recorded bug :s\.q\.bug/f, which the session's bugs store hasn't"
                        (draft-1 again {"f" (a "open" 1)} {:known {"bugs" #{}}})))
  (is (thrown-with-msg? Exception #"Question f.*:recorded :s\.component/draft.*isn't a bug's name"
                        (draft-1 (assoc-in again [:questions "f" :bug :recorded] :s.component/draft) {"f" (a "open" 1)})))
  (is (thrown-with-msg? Exception #"Question f.*:recorded and :description"
                        (draft-1 (assoc-in again [:questions "f" :bug :description] "Crash") {"f" (a "open" 1)}))))

;; ---------------------------------------------------------------- one page meeting one recorded bug twice

(defn- finding-on
  "A finding question whose :bug is `bug`, offering a fix, Leave open and Work around."
  [bug]
  {:description "X" :bug bug
   :options {"fix" {:description "Fix"}
             "open" {:description "Leave open" :bug :open}
             "work" {:description "Work around: avoid X" :bug :workaround}}})

(def ^:private known-f {"bugs" #{:s.p.bug/f :s.component/draft}})

(deftest two-findings-naming-one-recorded-bug-keep-both-workarounds
  (let [sc {:rev 1 :kind "decisions"
            :questions {"f" (finding-on {:recorded :s.p.bug/f :affects {"draft" "d"}})
                        "g" (assoc-in (finding-on {:recorded :s.p.bug/f :affects {"draft" "d"}}) [:options "work" :description] "Work around: avoid Y")}}
        d  (draft-1 sc {"f" (a "work" 1) "g" (a "work" 1)} {:known known-f})]
    (is (= [{:name :s.p.bug/f :bug/workaround ["Work around: avoid X" "Work around: avoid Y"]}]
           (filter #(= :s.p.bug/f (:name %)) (get-in d [:entities "bugs"]))))))

(deftest one-page-cant-both-close-and-add-to-a-bug
  (let [sc {:rev 1 :kind "decisions"
            :questions {"c" {:description "Bug f: fixed?" :fixes :s.p.bug/f
                             :options {"fixed" {:description "Fixed: guarded" :bug :fixed} "no" {}}}
                        "f" (finding-on {:recorded :s.p.bug/f :affects {"draft" "d"}})}}
        ctx {:known known-f :affecting {:s.p.bug/f {:s.p.claim/f.affects.draft "Ann"}}}]
    (is (thrown-with-msg? Exception #"Questions c close bug :s\.p\.bug/f and f add to it"
                          (draft-1 sc {"c" (a "fixed" 1) "f" (a "open" 1)} ctx)))
    (is (some? (draft-1 sc {"c" (a "fixed" 1) "f" (a "fix" 1)} ctx)) "a fix choice on the finding adds nothing")))

(deftest the-last-claims-owner-closing-records-their-fix
  (let [d (draft-1 closing {"c" (a "fixed" 1)} {:by "Bob" :known {"bugs" #{:s.q.bug/f}}
                                                 :affecting {:s.q.bug/f {:s.r.claim/g.affects.draft "Bob"}}})]
    (is (= [{:name :s.q.bug/f :bug/fix "Fixed: guarded X"}] (filter :bug/fix (get-in d [:entities "bugs"]))))))

(deftest a-recorded-bug-on-an-unknown-component-defines-it-once
  (let [sc {:rev 1 :kind "decisions"
            :questions {"f" (finding-on {:recorded :s.p.bug/f :affects {"cli" "c"}})
                        "g" (finding-on {:recorded :s.p.bug/f :affects {"cli" "c"}})}}
        d  (draft-1 sc {"f" (a "open" 1) "g" (a "open" 1)} {:known known-f})]
    (is (= 1 (count (filter #(= :s.component/cli (:name %)) (get-in d [:entities "bugs"])))))))

(deftest a-recorded-bug-with-an-empty-affects-is-refused
  (is (thrown-with-msg? Exception #"Question f.*:affects"
                        (draft-1 {:rev 1 :kind "decisions" :questions {"f" (finding-on {:recorded :s.p.bug/f :affects {}})}}
                                 {"f" (a "open" 1)} {:known known-f}))))

;; ---------------------------------------------------------------- several picks, rankings, ratings

(def ^:private several
  {1 {:rev 1 :kind "decisions"
      :questions {"q" {:description "Which?" :options {"x" {:description "1A"} "y" {:pick-if "speed matters"} "z" {}}}}}})

(defn- decisions-of [d] (into {} (map (juxt :name identity)) (get-in d [:claims "decisions"])))

(deftest each-of-several-picks-is-the-persons-claim
  (let [d  (run-draft several {"q" (a ["x" "y"] 1) "q-confidence" (a "high" 1)})
        cs (decisions-of d)]
    (is (= {:s.p.claim/q.x ["Ann" :person true :high] :s.p.claim/q.y ["Ann" :person true :high] :s.p.claim/q.z ["M" :llm nil nil]}
           (update-vals cs (juxt :claim/by :claim/origin :rdf/asserted :rating/confidence))))
    (is (= [["Chosen on page p, revision 1."] ["speed matters"]]
           (map (comp :claim/basis cs) [:s.p.claim/q.x :s.p.claim/q.y])) "unranked: no place, so no preference")
    (is (= [[:name :s.p.claim/q.x] ["Offered as an option on page p." "Not picked; picked: x, y."]]
           ((juxt :claim/alternativeTo :claim/basis) (cs :s.p.claim/q.z))))
    (is (= [[] []] ((juxt :for-llm :deferred) d)) "none left for the LLM to state as its own"))
  (testing "the note is the basis of every pick"
    (is (= [["Both."] ["Both."]]
           (keep #(when (:rdf/asserted %) (:claim/basis %))
                 (vals (decisions-of (run-draft several {"q" (a ["x" "y"] 1) "q-note" (a "Both." 1)}))))))))

(deftest a-ranking-keeps-each-picks-place
  (let [cs (decisions-of (run-draft (assoc-in several [1 :questions "q" :ranked] true) {"q" (a ["z" "x"] 1)}))]
    (is (= ["Ranked 1 of 2 on page p, revision 1." "Ranked 2 of 2 on page p, revision 1." "Not ranked; ranked: z, x."]
           (map (comp peek :claim/basis cs) [:s.p.claim/q.z :s.p.claim/q.x :s.p.claim/q.y])))))

(deftest a-lists-edges
  (testing "no pick: deferred"
    (let [d (run-draft several {"q" (a [] 1)})]
      (is (= [["q"] [] {}] ((juxt :deferred :for-llm :claims) d)))))
  (testing "one ruled-out pick holds the whole answer back, naming all of it"
    (let [d (run-draft several {"q" (a ["x" "y"] 1) "moot" (a {"q=y" "r"} 1)})]
      (is (= [[{:question "q" :value "y" :picks ["x" "y"]}] {}] ((juxt :ruled-out :claims) d)))))
  (testing "a pick the sidecar has no option for goes to the LLM; the others are recorded"
    (let [d (run-draft several {"q" (a ["x" "new"] 1)})]
      (is (= [{:question "q" :rev 1 :value ["new"]}] (:for-llm d)))
      (is (:rdf/asserted ((decisions-of d) :s.p.claim/q.x)))))
  (testing "only a left-out pick: deferred"
    (is (= ["q"] (:deferred (run-draft (assoc-in several [1 :questions "q" :left-out] ["defer"]) {"q" (a ["defer"] 1)})))))
  (testing "an option that settles a bug is answered alone"
    (let [sc {1 {:rev 1 :kind "decisions"
                 :questions {"f" {:bug {:description "B" :affects {"c" "C"}} :options {"fix" {} "open" {:bug :open}}}}}}]
      (is (thrown-with-msg? Exception #"answered fix, open, but open says" (run-draft sc {"f" (a ["fix" "open"] 1)})))
      (is (seq (get-in (run-draft sc {"f" (a ["open"] 1)}) [:claims "bugs"]))))))

(def ^:private rating
  {1 {:rev 1 :kind "decisions"
      :questions {"sev" {:description "How much does each matter?" :kind "requirements"
                         :options {"must" {:description "Must"} "skip" {:description "Skip"}}
                         :items {"crash" {:description "Crash on empty input"} "typo" {:description "Typo"} "slow" {}}}}}})

(deftest a-ratings-items-are-questions-of-their-own
  (let [d  (run-draft rating {"sev.crash" (a "must" 1) "sev.typo" (a "skip" 1) "sev.typo-note" (a "Nobody reads it." 1)
                              "sev-confidence" (a "medium" 1) "sev.typo-confidence" (a "high" 1)})
        cs (into {} (map (juxt :name identity)) (get-in d [:claims "requirements"]))]
    (is (= [["Ann" true :medium] ["Ann" true :high] ["M" nil nil]]
           (map (comp (juxt :claim/by :rdf/asserted :rating/confidence) cs)
                [:s.p.claim/sev-crash.must :s.p.claim/sev-typo.skip :s.p.claim/sev-crash.skip]))
        "the rating's confidence, unless the item has its own")
    (is (= ["Nobody reads it."] (:claim/basis (cs :s.p.claim/sev-typo.skip))))
    (is (some #{{:name :s.p/sev-crash :description "How much does each matter? Crash on empty input"}}
              (get-in d [:entities "requirements"])))
    (is (= [["sev.slow"] []] ((juxt :deferred :unlisted) d)) "an item left alone is deferred by itself"))
  (testing "the rating's moot key makes every item moot; an item's own, only it"
    (is (= ["sev.crash" "sev.slow" "sev.typo"]
           (sort (:moot (run-draft rating {"sev.crash" (a "must" 1) "moot" (a {"sev" "r"} 1)})))))
    (is (= ["sev.crash"] (:moot (run-draft rating {"sev.crash" (a "must" 1) "moot" (a {"sev.crash" "r"} 1)})))))
  (testing "an item the sidecar lacks is named, not dropped, also beside a diff's hunks"
    (is (= [{:question "sev.extra" :value "must"}]
           (:unlisted (run-draft rating {"sev.extra" (a "must" 1) "d.3f" (a "accept" 1) "hunks" (a {"d" {"3f" {}}} 1)}))))
    (is (= [{:question "sev.crash" :value "must"}]
           (:unlisted (run-draft (update-in rating [1 :questions "sev"] dissoc :items) {"sev.crash" (a "must" 1)}))))))

(deftest a-rating-that-cant-be-read-is-refused-naming-it
  (doseq [[why change] {#"Rating sev has :items \{\}"   #(assoc-in % ["sev" :items] {})
                        #"Rating sev has no :options"   #(update % "sev" dissoc :options)
                        #"Rating sev has :ranked"       #(assoc-in % ["sev" :ranked] true)
                        #"sev.crash is also a question" #(assoc % "sev.crash" {:options {"x" {}}})}]
    (is (thrown-with-msg? Exception why (run-draft (update-in rating [1 :questions] change) {})))))

;; ---------------------------------------------------------------- the condition of each answer

(defn- at-min [m] (format "2026-12-26T10:%02d:00Z" m))
(defn- given [v m] {"value" v "rev" 1 "at" (at-min m)})
(defn- said [id v m] {"id" id "value" v "at" (at-min m)})

(defn- conditions-of
  "{question [condition text]} of questions q1 to q3, answered at minutes 10, 20 and 30, under the log `conditions`."
  [conditions]
  (let [d (draft/draft {:session "s" :page "p" :by "Ann" :model "M" :conditions conditions
                        :answers (into {"q1" (given "x" 10) "q2" (given ["x"] 20) "q3" (given "x" 30)}
                                       (for [c conditions] [(c "id") (dissoc c "id")]))
                        :sidecars {1 {:rev 1 :kind "decisions"
                                      :questions (into {} (for [q ["q1" "q2" "q3"]] [q {:options {"x" {} "y" {}}}]))}}})]
    (into {} (for [c (get-in d [:claims "decisions"]) :when (:rdf/asserted c)]
               [(first (re-seq #"q\d" (name (:name c)))) ((juxt :claim/condition :claim/condition-text) c)]))))

(deftest each-answer-has-the-condition-set-when-it-was-given
  (testing "changed partway: the answers before the change keep the earlier one"
    (is (= {"q1" [:tired nil] "q2" [:tired nil] "q3" [:distracted nil]}
           (conditions-of [(said "condition" "tired" 1) (said "condition" "distracted" 25)]))))
  (testing "set only later: answers from before it get the first one set"
    (is (= {"q1" [:tired nil] "q2" [:tired nil] "q3" [:rushed nil]}
           (conditions-of [(said "condition" "tired" 15) (said "condition" "rushed" 25)]))))
  (testing "a mis-click corrected before answering leaves no trace; cleared for good, none after"
    (is (= {"q1" [:tired nil] "q2" [nil nil] "q3" [nil nil]}
           (conditions-of [(said "condition" "energized" 1) (said "condition" "tired" 2) (said "condition" nil 15)]))))
  (testing "never set: none"
    (is (= #{[nil nil]} (set (vals (conditions-of []))))))
  (testing "other's text goes with other only, also when written just after an answer"
    (is (= {"q1" [:other "in a noisy room"] "q2" [:tired nil] "q3" [:other "on a train"]}
           (conditions-of [(said "condition" "other" 1) (said "condition-text" "in a noisy room" 11)
                           (said "condition" "tired" 15) (said "condition" "other" 25) (said "condition-text" "on a train" 26)]))))
  (testing "a text written for a later other isn't an earlier one's"
    (is (= [:other nil] (get (conditions-of [(said "condition" "other" 1) (said "condition" "tired" 15)
                                             (said "condition" "other" 25) (said "condition-text" "on a train" 26)]) "q1")))))

(deftest asking-on-the-page-isnt-an-answer
  (is (= [] (:unlisted (run-draft several {"q" (a ["x"] 1) "ask" (a {"ask" "ask-1" "anchor" "q" "kind" "more"} 1) "asks" (a [] 1)})))))
