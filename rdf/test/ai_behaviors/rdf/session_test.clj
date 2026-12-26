(ns ai-behaviors.rdf.session-test
  "A session recorded end to end in a temp project, with a usage written here: claim provenance,
  ratings' confidence and the resolves predicate, as simple-made-automated's usages define them."
  (:require [ai-behaviors.rdf.inputs]
            [ai-behaviors.rdf.session :as session]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [rdf-star :as rs]))

(def ^:private decisions-usage
  '{:entity  [:map [:claim/resolves [:vector :rdf/ref]] [:rating/essentiality [:vector :rdf/ref]] [:description :string]]
    :reifier [:map
              [:claim/by :string]
              [:claim/origin [:enum :person :llm]]
              [:claim/at inst?]
              [:claim/basis [:vector {:min 1} :string]]
              [:claim/evidence {:optional true} [:vector :string]]
              [:claim/condition {:optional true} [:enum :focused :energized :ordinary :tired :rushed :distracted :other]]
              [:claim/condition-text {:optional true} :string]
              [:rating/confidence {:optional true} [:enum :low :medium :high]]
              [:claim/alternativeTo {:optional true} :rdf/ref]
              [:claim/rejected {:optional true} :boolean]]})

(def ^:private sidecar
  {:page "p" :rev 1 :kind "decisions"
   :questions {"store" {:description "Where?" :options {"edn" {:description "EDN"} "sql" {:description "SQLite"}}}
               "free"  {:description "Format?" :options {"a" {} "b" {}}}}})

(def ^:private answers
  {"store"     {"value" "edn" "rev" 1 "at" "2026-12-11T10:00:00Z"}
   "free-note" {"value" "A log file." "rev" 1 "at" "2026-12-11T10:01:00Z"}})

(defn- done
  "A page's answers as the tests give them: {id {\"value\" \"rev\" \"at\"}}; `draft!` logs them."
  [answers] answers)

(def ^:private tick (atom 0))

(defn- answer!
  "Appends `answers` to the session's decisions.jsonl as html-channel writes them, each a line, then
  the reader's Done on their latest revision, at a time no other Done in the test has."
  [dir page answers]
  (let [rev (apply max 1 (keep #(get % "rev") (vals answers)))
        at  (str (.plusMillis (java.time.Instant/parse "2026-12-16T00:00:00Z") (swap! tick inc)))
        ls  (concat (for [[id v] (sort-by key answers)]
                      (merge {"page" page "id" id "session" (fs/file-name dir)} v))
                    [{"page" page "id" "status" "value" "done" "rev" rev "at" at "session" (fs/file-name dir)}])]
    (spit (io/file dir "decisions.jsonl") (apply str (for [l ls] (str (json/generate-string l) "\n"))) :append true)))

(defn- draft!
  "Logs `answers` on `page` with a Done (`answer!`), then drafts it."
  [dir page answers opts]
  (answer! dir page answers)
  (session/write-draft! dir page opts))

(defn- with-project [f]
  (let [root (fs/file (fs/create-temp-dir {:prefix "rdf-session"}))
        dir  (io/file root "ai" "html-channel" "s1")]
    (try
      (io/make-parents (io/file root "usages" "decisions.edn"))
      (spit (io/file root "usages" "decisions.edn") (pr-str decisions-usage))
      (fs/create-dirs dir)
      (spit (io/file dir "p@1.claims.edn") (pr-str sidecar))
      (f root (str dir))
      (finally (fs/delete-tree root)))))

(defn- by-name [path] (into {} (map (juxt :name identity)) (rs/reifiers path)))

(def ^:private llm-claim
  {:name :s1.p.claim/free.log :rdf/subject [:name :s1.p/free] :rdf/predicate :claim/resolves
   :rdf/object [:name :s1.p/free.log] :claim/by "Claude" :claim/origin :llm
   :claim/at #inst "2026-12-11" :claim/basis ["The note names a log file."]})

(deftest records-a-page-and-what-the-llm-adds
  (with-project
    (fn [_ dir]
      (let [d (draft! dir "p" (done answers) {:by "Ann" :model "Claude"})]
        (testing "the note-only answer is left to the LLM"
          (is (= [{:question "free" :rev 1 :note "A log file."}] (:for-llm d)))))
      (testing "additions that change what the person stated are refused, and nothing is written"
        (spit (session/additions-path dir "p")
              (pr-str {:claims {"decisions" [(assoc llm-claim :name :s1.p.claim/store.edn)]}}))
        (is (thrown-with-msg? Exception #"can't be recorded" (session/record-page! dir "p")))
        (is (not (fs/exists? (session/store-path dir "decisions")))))
      (spit (session/additions-path dir "p")
            (pr-str {:entities {"decisions" [{:name :s1.p/free.log :description "A log file"}]}
                     :claims   {"decisions" [llm-claim]}}))
      (is (= ["decisions"] (session/record-page! dir "p")))
      (let [rs (by-name (session/store-path dir "decisions"))]
        (testing "the person's choice is asserted; the lost option and the LLM's addition are quoted, stated by the LLM"
          (is (= [true :person] ((juxt :asserted? (comp :claim/origin :annotations)) (rs :s1.p.claim/store.edn))))
          (is (= [false :llm] ((juxt :asserted? (comp :claim/origin :annotations)) (rs :s1.p.claim/store.sql))))
          (is (= :llm (get-in (rs :s1.p.claim/free.log) [:annotations :claim/origin])))))
      (testing "the additions file is kept with the input, not left to apply again"
        (is (not (fs/exists? (session/additions-path dir "p")))))
      (testing "recorded again without additions, the page keeps the person's choice and drops the LLM's addition"
        (is (= ["decisions"] (session/record-page! dir "p")))
        (let [rs (by-name (session/store-path dir "decisions"))]
          (is (:asserted? (rs :s1.p.claim/store.edn)))
          (is (nil? (rs :s1.p.claim/free.log))))))))

(deftest records-the-llms-own-claims-only
  (with-project
    (fn [root dir]
      (let [f        (str (io/file root "mine.edn"))
            entities {"decisions" [{:name :s1.llm/free} {:name :s1.llm/free.log}]}
            mine     (assoc llm-claim :name :s1.llm.claim/free.log
                            :rdf/subject [:name :s1.llm/free] :rdf/object [:name :s1.llm/free.log])]
        (spit f (pr-str {:entities entities :claims {"decisions" [(assoc mine :claim/origin :person)]}}))
        (is (thrown-with-msg? Exception #"can't be recorded" (session/record-llm! dir f "Claude")))
        (spit f (pr-str {:entities entities :claims {"decisions" [mine]}}))
        (is (= ["decisions"] (session/record-llm! dir f "Claude")))))))

(deftest promotes-under-plain-names-and-refuses-collisions
  (with-project
    (fn [root dir]
      (draft! dir "p" (done (dissoc answers "free-note")) {:by "Ann" :model "Claude"})
      (session/record-page! dir "p")
      (let [project (str (io/file root "store" "decisions.edn"))
            renames {:s1.p/store :store-location :s1.p/store.edn :edn-files :s1.p.claim/store.edn :claim/store-in-edn}]
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "decisions.edn")) "tester")
        (is (= (vec (vals renames)) (session/promote! (session/store-path dir "decisions") project renames)))
        (let [c (:annotations (get (by-name project) :claim/store-in-edn))]
          (testing "the promoted claim keeps who stated it and when, and names where it came from"
            (is (= ["Ann" :person #inst "2026-12-11T10:00:00Z"] ((juxt :claim/by :claim/origin :claim/at) c)))
            (is (some #{"Promoted from :s1.p.claim/store.edn"} (:claim/evidence c))))
          (testing "its triple is asserted under the plain names"
            (is (= [:store-location :claim/resolves :edn-files] (:triple (get (by-name project) :claim/store-in-edn))))))
        (testing "promoting onto a name the project has is refused"
          (is (thrown-with-msg? Exception #"already in"
                                (session/promote! (session/store-path dir "decisions") project renames))))))))

(deftest a-person-confirms-an-llm-claim-on-its-triple
  (with-project
    (fn [_ dir]
      (draft! dir "p" (done (dissoc answers "free-note")) {:by "Ann" :model "Claude"})
      (session/record-page! dir "p")
      (let [path (session/store-path dir "decisions")
            n    (session/confirm! path :s1.p.claim/store.sql {:by "Ann" :model "M" :basis "Checked: SQLite fits too."})
            rs   (by-name path)]
        (is (= :s1.p.claim/store.sql.confirmed-by-Ann n))
        (is (= [[:s1.p/store :claim/resolves :s1.p/store.sql] true :person]
               ((juxt :triple :asserted? (comp :claim/origin :annotations)) (rs n))))
        (is (thrown-with-msg? Exception #"No claim" (session/confirm! path :s1.p.claim/nope {:by "Ann" :model "M" :basis "x"})))))))

;; ---------------------------------------------------------------- store writes: edges

(defn- a [v rev] {"value" v "rev" rev "at" "2026-12-12T10:00:00Z"})

(defn- with-pages
  "Calls (f root session-dir) in a temp project with decisions and assumptions usages,
  and each of `pages` ({page sidecar}) as <page>@1.claims.edn of session s."
  [pages f]
  (let [root (fs/file (fs/create-temp-dir {:prefix "rdf-session"}))
        dir  (io/file root "ai" "html-channel" "s")]
    (try
      (doseq [k ["decisions" "assumptions"]]
        (io/make-parents (io/file root "usages" (str k ".edn")))
        (spit (io/file root "usages" (str k ".edn")) (pr-str decisions-usage)))
      (fs/create-dirs dir)
      (doseq [[page sc] pages] (spit (io/file dir (str page "@1.claims.edn")) (pr-str sc)))
      (f root (str dir))
      (finally (fs/delete-tree root)))))

(defn- with-page [sidecar f] (with-pages {"p" sidecar} f))

(def ^:private one-question {:rev 1 :kind "decisions" :questions {"d" {:options {"x" {} "y" {}}}}})

(def ^:private two-kinds
  {:rev 1 :kind "decisions" :questions {"a" {:kind "assumptions" :options {"x" {} "y" {}}} "d" {:options {"x" {} "y" {}}}}})

(def ^:private own-llm-claim
  {:name :s.llm.claim/q.x :rdf/subject [:name :s.llm/q] :rdf/predicate :claim/resolves :rdf/object [:name :s.llm/q.x]
   :rdf/asserted true :claim/by "M" :claim/origin :llm :claim/at #inst "2026-12-11" :claim/basis ["x"]})

(deftest a-page-isnt-drafted-before-done
  (with-page one-question
    (fn [_ dir]
      (spit (io/file dir "decisions.jsonl") (str (json/generate-string {"page" "p" "id" "d" "value" "x" "rev" 1 "at" "t"}) "\n"))
      (is (thrown-with-msg? Exception #"isn't done" (session/write-draft! dir "p" {:by "Ann" :model "M"})))
      (is (not (fs/exists? (session/draft-path dir "p")))))))

(defn- spoil-decisions-additions!
  "Writes additions holding the LLM's decisions claim with a confidence the usage lacks: the additions check
  passes it (it only adds), the store refuses it, after the page's other store took its entries in the build."
  [dir page]
  (spit (session/additions-path dir page)
        (pr-str {:entities {"decisions" [{:name (keyword (str "s." page) "d.z")}]}
                 :claims {"decisions" [{:name (keyword (str "s." page ".claim") "d.z") :rdf/subject [:name (keyword (str "s." page) "d")]
                                        :rdf/predicate :claim/resolves :rdf/object [:name (keyword (str "s." page) "d.z")]
                                        :claim/by "M" :claim/origin :llm :claim/at #inst "2026-12-12" :claim/basis ["z"]
                                        :rating/confidence :bogus}]}})))

(deftest a-refused-entry-writes-nothing-in-any-store
  (with-page
    {:rev 1 :kind "decisions" :questions {"a" {:kind "assumptions" :options {"x" {}}} "d" {:options {"x" {}}}}}
    (fn [_ dir]
      (draft! dir "p" (done {"a" (a "x" 1) "d" (a "x" 1)}) {:by "Ann" :model "M"})
      (spoil-decisions-additions! dir "p")
      (is (thrown? Exception (session/record-page! dir "p")))
      (is (empty? (filter #(re-find #"\.edn$" (str %)) (fs/list-dir (io/file dir "rdf") "{assumptions,decisions}*")))
          "no store, staged copy or snapshot left")
      (testing "the fixed page records in full"
        (fs/delete (session/additions-path dir "p"))
        (draft! dir "p" (done {"a" (a "x" 1) "d" (a "x" 1) "d-confidence" (a "low" 1)})
                              {:by "Ann" :model "M"})
        (is (= ["assumptions" "decisions"] (session/record-page! dir "p")))
        (is (= 1 (count (rs/reifiers (session/store-path dir "assumptions")))))
        (is (empty? (fs/glob (io/file dir "rdf") "*.build*")) "no staged file left")))))

(deftest a-stores-existing-entries-survive-a-refused-page
  (with-page
    {:rev 1 :kind "decisions" :questions {"a" {:kind "assumptions" :options {"x" {}}} "d" {:options {"x" {}}}}}
    (fn [root dir]
      (let [f (str (io/file root "mine.edn"))]
        (spit f (pr-str {:entities {"decisions" [{:name :s.llm/q} {:name :s.llm/q.x}]}
                         :claims {"decisions" [own-llm-claim]}}))
        (session/record-llm! dir f "M"))
      (let [before (slurp (session/store-path dir "decisions"))]
        (draft! dir "p" (done {"a" (a "x" 1) "d" (a "x" 1)}) {:by "Ann" :model "M"})
        (spoil-decisions-additions! dir "p")
        (is (thrown? Exception (session/record-page! dir "p")))
        (is (= before (slurp (session/store-path dir "decisions"))))
        (is (not (fs/exists? (session/store-path dir "assumptions"))))))))

(deftest names-written-twice-are-refused
  (with-page one-question
    (fn [_ dir]
      (draft! dir "p" (done {"d" (a "x" 1)}) {:by "Ann" :model "M"})
      (spit (session/additions-path dir "p")
            (pr-str {:entities {"decisions" [{:name :s.p/z :description "one"} {:name :s.p/z :description "two"}]}}))
      (is (thrown-with-msg? Exception #"Names would merge" (session/record-page! dir "p")))
      (is (not (fs/exists? (session/store-path dir "decisions")))))))

(deftest two-people-confirm-one-claim
  (with-page one-question
    (fn [_ dir]
      (draft! dir "p" (done {"d" (a "x" 1)}) {:by "Ann" :model "M"})
      (session/record-page! dir "p")
      (let [path (session/store-path dir "decisions")]
        (is (= :s.p.claim/d.y.confirmed-by-Ann (session/confirm! path :s.p.claim/d.y {:by "Ann" :model "M" :basis "first"})))
        (session/confirm! path :s.p.claim/d.y {:by "Bob" :model "M" :basis "second"})
        (testing "both confirmations stay, as the person's reifiers on the triple"
          (is (= #{"Ann" "Bob"}
                 (->> (rs/reifiers path)
                      (filter #(and (= [:s.p/d :claim/resolves :s.p/d.y] (:triple %))
                                    (= :person (get-in % [:annotations :claim/origin]))))
                      (keep #(get-in % [:annotations :claim/by]))
                      set))))
        (testing "the same person confirming twice is refused"
          (is (thrown-with-msg? Exception #"Names would merge" (session/confirm! path :s.p.claim/d.y {:by "Ann" :model "M" :basis "again"}))))))))

(deftest promotion-is-all-or-nothing
  (with-page one-question
    (fn [root dir]
      (draft! dir "p" (done {"d" (a "x" 1)}) {:by "Ann" :model "M"})
      (session/record-page! dir "p")
      (let [project (str (io/file root "store" "decisions.edn"))
            from    (session/store-path dir "decisions")]
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "decisions.edn")) "t")
        (testing "a claim without its entities"
          (is (thrown? Exception (session/promote! from project {:s.p.claim/d.x :claim/plain})))
          (is (empty? (rs/reifiers project))))
        (testing "two session names onto one plain name"
          (is (thrown-with-msg? Exception #"Names would merge"
                                (session/promote! from project {:s.p/d.x :plain :s.p/d.y :plain})))
          (is (empty? (rs/q project '[:find [?n ...] :where [_ :name ?n]]))))))))

(deftest review-can-un-assert-a-recorded-claim
  (testing "#=curate's `record` un-asserts a claim by naming it: {:name n :rdf/asserted false}"
    (with-pages {"p" two-kinds}
      (fn [root dir]
        (draft! dir "p" (done {"d" (a "x" 1)}) {:by "Ann" :model "M"})
        (session/record-page! dir "p")
        (let [path (session/store-path dir "decisions")
              f    (str (io/file root "unassert.edn"))]
          (spit f (pr-str [{:name :s.p.claim/d.x :rdf/asserted false}]))
          (is (= path (session/record-entries! path f "M")))
          (is (not (:asserted? (first (filter #(= :s.p.claim/d.x (:name %)) (rs/reifiers path)))))))))))

(deftest a-stale-build-file-from-a-killed-run-doesnt-block
  (with-pages {"p" two-kinds}
    (fn [_ dir]
      (draft! dir "p" (done {"a" (a "x" 1) "d" (a "x" 1)}) {:by "Ann" :model "M"})
      (io/make-parents (session/store-path dir "decisions"))
      (spit (str (io/file dir "rdf" "decisions.build.edn")) "{:usage \"x\" :log []}")
      (is (= ["assumptions" "decisions"] (session/record-page! dir "p"))))))

(deftest two-pages-recorded-at-once-both-land
  (testing "two processes (here threads) record two pages at once: each build holds the session's lock, so both land"
    (with-pages {"p" two-kinds "q" two-kinds}
      (fn [_ dir]
        (draft! dir "p" (done {"a" (a "x" 1) "d" (a "x" 1)}) {:by "Ann" :model "M"})
        (draft! dir "q" (done {"a" (a "y" 1) "d" (a "y" 1)}) {:by "Ann" :model "M"})
        (let [results (doall (map deref [(future (try (session/record-page! dir "p") (catch Exception e e)))
                                         (future (try (session/record-page! dir "q") (catch Exception e e)))]))
              names   (set (rs/q (session/store-path dir "decisions") '[:find [?n ...] :where [_ :name ?n]]))]
          (is (not-any? #(instance? Exception %) results) (pr-str (map #(if (instance? Exception %) (ex-message %) %) results)))
          (is (and (names :s.p.claim/d.x) (names :s.q.claim/d.y)))
          (is (= ["record-page" "record-page"] (map :cmd (ai-behaviors.rdf.inputs/read-log dir)))))))))

(deftest a-draft-without-a-model-is-refused-with-a-reason
  (with-pages {"p" two-kinds}
    (fn [_ dir]
      (draft! dir "p" (done {"d" (a "x" 1)}) {:by "Ann" :model "M"})
      (spit (session/draft-path dir "p") (pr-str (dissoc (read-string (slurp (session/draft-path dir "p"))) :model)))
      (is (thrown-with-msg? Exception #"run draft" (session/record-page! dir "p")))
      (is (not (fs/exists? (session/store-path dir "decisions")))))))

;; ---------------------------------------------------------------- review and promotion

(deftest review-writes-changes-and-the-llms-own-claims-and-ratings-only
  (let [existing #{:s.p.claim/d.x}
        problems #(map :name (session/review-problems existing "M" %))
        claim    {:rdf/subject [:name :s.p/d] :rdf/predicate :storedIn :rdf/object [:name :git]}]
    (testing "a change to a recorded entry, the LLM's own rating and claim, a described entity: accepted"
      (is (empty? (problems [{:name :s.p.claim/d.x :rdf/asserted false}
                             (merge claim {:name :r/x :rdf/predicate :rating/essentiality :claim/origin :llm :claim/by "M"})
                             (merge claim {:name :c/derived :claim/origin :llm :claim/by "M"})
                             {:name :git :description "The repo's history"}]))))
    (testing "a new claim as a person, or signed by another name, and an entity asserting a triple: refused"
      (is (= [:c/as-ann :c/other :e/x]
             (problems [(merge claim {:name :c/as-ann :claim/origin :person :claim/by "Ann"})
                        (merge claim {:name :c/other :claim/origin :llm :claim/by "Other"})
                        {:name :e/x :storedIn [[:name :git]]}]))))))

(deftest review-refuses-a-claim-in-the-users-name
  (with-page one-question
    (fn [root dir]
      (draft! dir "p" (done {"d" (a "x" 1)}) {:by "Ann" :model "M"})
      (session/record-page! dir "p")
      (let [path   (session/store-path dir "decisions")
            f      (str (io/file root "review.edn"))
            before (slurp path)]
        (spit f (pr-str [{:name :s.p.claim/d.x :rdf/asserted false}
                         {:name :s.p.claim/d.why :rdf/subject [:name :s.p/d] :rdf/predicate :claim/resolves
                          :rdf/object [:name :s.p/d.x] :rdf/asserted true :claim/by "Ann" :claim/origin :person
                          :claim/at #inst "2026-12-12" :claim/basis ["Never said."]}]))
        (is (thrown-with-msg? Exception #"Review can't write" (session/record-entries! path f "M")))
        (is (= before (slurp path)) "nothing written, not even the un-assertion")))))

(deftest promotion-names-only-what-the-store-has-and-carries-confirmations
  (with-page one-question
    (fn [root dir]
      (draft! dir "p" (done {"d" (a "x" 1)}) {:by "Ann" :model "M"})
      (session/record-page! dir "p")
      (let [from    (session/store-path dir "decisions")
            project (str (io/file root "store" "decisions.edn"))
            renames {:s.p/d :store :s.p/d.x :edn :s.p.claim/d.x :claim/edn}]
        (session/confirm! from :s.p.claim/d.x {:by "Bob" :model "M" :basis "Agreed."})
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "decisions.edn")) "t")
        (testing "a name the session store hasn't is refused, writing nothing"
          (is (thrown-with-msg? Exception #"Not in the session store" (session/promote! from project (assoc renames :s.p/typo :x))))
          (is (empty? (rs/q project '[:find [?n ...] :where [_ :name ?n]]))))
        (testing "a promoted claim's confirmation follows it, renamed after its plain name"
          (is (some #{:claim/edn.confirmed-by-Bob} (session/promote! from project renames)))
          (is (= "Bob" (get-in (by-name project) [:claim/edn.confirmed-by-Bob :annotations :claim/by]))))))))

;; ---------------------------------------------------------------- review and promotion: edges

(def ^:private triple {:rdf/subject [:name :s.p/d] :rdf/object [:name :git]})

(defn- problems [entries] (map :name (session/review-problems #{} "M" entries)))

(deftest a-rating-in-the-users-name-is-held-to-the-same-rule-as-a-claim
  (testing "an essential rating binds at once (R-drop) and bb unconfirmed never lists a person's: review shouldn't state one as the user"
    (is (= [:r/as-ann]
           (problems [(merge triple {:name :r/as-ann :rdf/predicate :rating/essentiality :rdf/asserted true
                                     :claim/origin :person :claim/by "Ann"})])))))

(deftest a-reifier-without-a-predicate-is-a-problem-not-a-crash
  (is (= [:c/no-predicate] (problems [(merge triple {:name :c/no-predicate :claim/origin :llm :claim/by "M"})]))))

(deftest an-empty-model-signs-nothing
  (is (= [:c/blank] (map :name (session/review-problems #{} "" [(merge triple {:name :c/blank :rdf/predicate :storedIn
                                                                               :claim/origin :llm :claim/by ""})])))))

(deftest a-confirmation-the-user-renamed-keeps-the-users-name
  (let [state [{:name :s.p/d} {:name :s.p/d.x}
               {:name :s.p.claim/d.x :rdf/subject [:name :s.p/d] :rdf/predicate :claim/resolves :rdf/object [:name :s.p/d.x]}
               {:name :s.p.claim/d.x.confirmed-by-Bob :rdf/subject [:name :s.p/d] :rdf/predicate :claim/resolves
                :rdf/object [:name :s.p/d.x]}]
        {:keys [renames]} (session/promotion state {:s.p/d :store :s.p/d.x :edn :s.p.claim/d.x :claim/edn
                                                     :s.p.claim/d.x.confirmed-by-Bob :claim/bob-agrees})]
    (is (= :claim/bob-agrees (renames :s.p.claim/d.x.confirmed-by-Bob)))))

(deftest a-record-file-in-the-wrong-shape-is-refused-writing-nothing
  (testing "record takes a vector of entries; record-llm's {:entities … :claims …} map is a likely mix-up"
    (let [root (fs/file (fs/create-temp-dir {:prefix "review-edges"}))
          path (str (io/file root "decisions.edn"))
          f    (str (io/file root "entries.edn"))]
      (try
        (spit (io/file root "u.edn") (pr-str '{:entity [:map [:description :string]]
                                                :reifier [:map [:claim/by :string] [:claim/origin [:enum :person :llm]]]}))
        (rs/init! path (str (io/file root "u.edn")) "t")
        (rs/record! path [{:name :x}] "t")
        (let [before (slurp path)]
          (spit f (pr-str {:entities {"decisions" [{:name :y}]}}))
          (is (thrown-with-msg? Exception #"vector" (session/record-entries! path f "M")))
          (is (= before (slurp path))))
        (finally (fs/delete-tree root))))))

;; ---------------------------------------------------------------- proposals put to the person

(def ^:private llm-rating
  {:name :s.llm.rating/q.x :rdf/subject [:name :s.llm.claim/q.x] :rdf/predicate :rating/essentiality
   :rdf/object [:name :essentiality/essential] :rdf/asserted true
   :claim/by "M" :claim/origin :llm :claim/at #inst "2026-12-11" :claim/basis ["It carries the design."]
   :rating/confidence :high})

(defn- with-proposals
  "Calls (f root dir llm-file) in a session whose decisions store holds the LLM's claim and its rating,
  proposed on page p: \"c\" the claim, \"r\" the rating."
  [f]
  (with-page {:rev 1 :kind "decisions"
              :proposals {"c" {:store "decisions" :name :s.llm.claim/q.x} "r" {:store "decisions" :name :s.llm.rating/q.x}}}
    (fn [root dir]
      (let [file (str (io/file root "llm.edn"))]
        (spit file (pr-str {:entities {"decisions" [{:name :s.llm/q} {:name :s.llm/q.x} {:name :essentiality/essential}]}
                            :claims   {"decisions" [own-llm-claim llm-rating]}}))
        (session/record-llm! dir file "M")
        (f root dir)))))

(deftest a-page-confirms-rejects-and-rates-the-llms-proposals
  (with-proposals
    (fn [_ dir]
      (let [path (session/store-path dir "decisions")]
        (testing "confirming the claim and giving the rating the other value"
          (draft! dir "p" (done {"c" (a "confirm" 1) "r" (a "essentiality/accidental" 1) "r-confidence" (a "medium" 1)})
                                {:by "Ann" :model "M"})
          (session/record-page! dir "p")
          (let [rs (by-name path)]
            (is (= :person (get-in rs [:s.llm.claim/q.x.confirmed-by-Ann :annotations :claim/origin])))
            (is (= [:s.llm.claim/q.x :rating/essentiality :essentiality/accidental]
                   (:triple (rs :s.llm.rating/q.x.rated-by-Ann))))
            (is (= :medium (get-in rs [:s.llm.rating/q.x.rated-by-Ann :annotations :rating/confidence]))))
          (is (some? (rs/check! path))))))))

(deftest a-page-rejects-a-claim-proposal
  (with-proposals
    (fn [_ dir]
      (draft! dir "p" (done {"c" (a "reject" 1)}) {:by "Ann" :model "M"})
      (session/record-page! dir "p")
      (is (true? (get-in (by-name (session/store-path dir "decisions"))
                         [:s.llm.claim/q.x.rejected-by-Ann :annotations :claim/rejected]))))))

(deftest a-chat-confirmation-names-its-reporter-and-a-ratings-needs-a-confidence
  (with-proposals
    (fn [_ dir]
      (let [path (session/store-path dir "decisions")
            before (slurp path)]
        (is (thrown-with-msg? Exception #"names the model"
                              (session/confirm! path :s.llm.claim/q.x {:by "Ann" :model " " :basis "ok"})))
        (is (thrown-with-msg? Exception #"needs a confidence"
                              (session/confirm! path :s.llm.rating/q.x {:by "Ann" :model "M" :basis "ok"})))
        (is (= before (slurp path)))
        (is (= :s.llm.rating/q.x.confirmed-by-Ann
               (session/confirm! path :s.llm.rating/q.x {:by "Ann" :model "M" :basis "ok" :confidence :high})))
        (let [c (get-in (by-name path) [:s.llm.rating/q.x.confirmed-by-Ann :annotations])]
          (is (= ["Confirmed in chat, reported by M"] (:claim/evidence c)))
          (is (= :high (:rating/confidence c))))))))

(deftest a-proposal-without-a-store-is-refused-by-name
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"store"
                        (#'session/stores-context #(str "/nonexistent/" % ".edn") {1 {:proposals {"c" {:name :s.llm.claim/x}}}}))))

(deftest a-page-confirming-what-chat-already-confirmed-still-records-the-rest
  (with-proposals
   (fn [_ dir]
     (let [path (session/store-path dir "decisions")]
       (session/confirm! path :s.llm.claim/q.x {:by "Ann" :model "M" :basis "said so in chat"})
       (draft! dir "p" {"c" (a "confirm" 1) "r" (a "essentiality/accidental" 1)
                                                               "r-confidence" (a "low" 1)}
                             {:by "Ann" :model "M"})
       (session/record-page! dir "p")
       (is (contains? (set (map :name (rs/reifiers path))) :s.llm.rating/q.x.rated-by-Ann)
           "a confirmation chat already recorded is skipped, the rest recorded")))))

(deftest a-confidence-the-usage-lacks-is-refused-before-writing
  (with-proposals
   (fn [_ dir]
     (let [path (session/store-path dir "decisions")]
       (is (thrown-with-msg? clojure.lang.ExceptionInfo #"(?i)confidence"
                             (session/confirm! path :s.llm.rating/q.x {:by "Ann" :model "M" :basis "ok" :confidence :HIGH})))))))

;; ---------------------------------------------------------------- re-rating and promotion of a person's acts

(defn- answer-page!
  "Writes page `page` proposing the LLM's rating (\"r\") and claim (\"c\"), and records `answers` on it."
  [dir page answers]
  (spit (io/file dir (str page "@1.claims.edn"))
        (pr-str {:rev 1 :kind "decisions"
                 :proposals {"c" {:store "decisions" :name :s.llm.claim/q.x} "r" {:store "decisions" :name :s.llm.rating/q.x}}}))
  (let [d (draft! dir page (done answers) {:by "Ann" :model "M"})]
    (session/record-page! dir page)
    d))

(deftest a-person-re-rates-across-pages
  (with-proposals
    (fn [_ dir]
      (let [path     (session/store-path dir "decisions")
            standing #(set (filter (fn [n] (re-find #"-by-Ann$" (str n)))
                                  (rs/q path '[:find [?n ...] :where [?r :rdf/asserted true] [?r :name ?n]])))]
        (answer-page! dir "p" {"r" (a "essentiality/accidental" 1) "r-confidence" (a "medium" 1)})
        (is (= #{:s.llm.rating/q.x.rated-by-Ann} (standing)))
        (answer-page! dir "q" {"r" (a "essentiality/essential" 1) "r-confidence" (a "high" 1)})
        (is (= #{:s.llm.rating/q.x.confirmed-by-Ann} (standing)))
        (answer-page! dir "r2" {"r" (a "essentiality/accidental" 1) "r-confidence" (a "low" 1)})
        (is (= #{:s.llm.rating/q.x.rated-by-Ann} (standing)))
        (is (= [:s.llm.rating/q.x.rated-by-Ann]
               (:already (answer-page! dir "r3" {"r" (a "essentiality/accidental" 1) "r-confidence" (a "low" 1)}))))
        (is (some? (rs/check! path)))))))

(deftest promotion-carries-a-persons-rejection-and-rating
  (with-proposals
    (fn [root dir]
      (answer-page! dir "p" {"c" (a "reject" 1) "r" (a "essentiality/accidental" 1) "r-confidence" (a "medium" 1)})
      (let [from    (session/store-path dir "decisions")
            project (str (io/file root "store" "decisions.edn"))]
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "decisions.edn")) "t")
        (let [written (set (session/promote! from project {:s.llm/q :q :s.llm/q.x :x :essentiality/essential :essentiality/essential
                                                            :essentiality/accidental :essentiality/accidental
                                                            :s.llm.claim/q.x :claim/x :s.llm.rating/q.x :rating/x}))]
          (is (contains? written :claim/x.rejected-by-Ann))
          (is (contains? written :rating/x.rated-by-Ann)))))))

(defn- standing-acts [path]
  (set (filter #(re-find #"-by-Ann$" (str %)) (rs/q path '[:find [?n ...] :where [?r :rdf/asserted true] [?r :name ?n]]))))

(deftest a-rejection-then-a-confirmation-across-pages-passes-the-store
  (with-proposals
    (fn [_ dir]
      (let [path (session/store-path dir "decisions")]
        (answer-page! dir "p" {"c" (a "reject" 1)})
        (answer-page! dir "q" {"c" (a "confirm" 1)})
        (is (= #{:s.llm.claim/q.x.confirmed-by-Ann} (set (filter #(re-find #"q\.x\.[a-z]+-by-Ann$" (str %)) (standing-acts path)))))
        (is (false? (get-in (into {} (map (juxt :name identity)) (rs/reifiers path))
                            [:s.llm.claim/q.x.rejected-by-Ann :annotations :claim/rejected])))
        (is (some? (rs/check! path)))))))

(deftest a-restated-answer-keeps-one-basis
  (with-proposals
    (fn [_ dir]
      (let [path (session/store-path dir "decisions")]
        (answer-page! dir "p" {"r" (a "essentiality/accidental" 1) "r-note" (a "first" 1) "r-confidence" (a "low" 1)})
        (answer-page! dir "q" {"r" (a "essentiality/essential" 1) "r-confidence" (a "low" 1)})
        (answer-page! dir "r2" {"r" (a "essentiality/accidental" 1) "r-note" (a "second" 1) "r-confidence" (a "low" 1)})
        (is (= ["second"] (get-in (into {} (map (juxt :name identity)) (rs/reifiers path))
                                  [:s.llm.rating/q.x.rated-by-Ann :annotations :claim/basis]))
            "a restated answer's basis should be the new one")
        (is (some? (rs/check! path)))))))

(deftest promotion-defines-rating-values-the-project-lacks
  (with-proposals
    (fn [root dir]
      (answer-page! dir "p" {"r" (a "essentiality/accidental" 1) "r-confidence" (a "medium" 1)})
      (let [from    (session/store-path dir "decisions")
            project (str (io/file root "store" "decisions.edn"))]
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "decisions.edn")) "t")
        (is (seq (session/promote! from project {:s.llm/q :q :s.llm/q.x :x :s.llm.claim/q.x :claim/x :s.llm.rating/q.x :rating/x}))
            "renames name what the user picked; rating values are shared names the project may lack")
        (is (contains? (set (rs/q project '[:find [?n ...] :where [_ :name ?n]])) :essentiality/accidental))
        (is (some? (rs/check! project)))))))

;; ---------------------------------------------------------------- against simple-made-automated's own usages

(def ^:private sma-usages
  "The pinned simple-made-automated's usages/: the tests below copy them into a project's own usages/."
  (session/pinned-usages))

(defn- a1 [v] {"value" v "rev" 1 "at" "2026-12-12T10:00:00Z"})

(def ^:private finding-sidecar
  {:page "p" :rev 1 :kind "decisions"
   :questions {"f" {:description "Bug: the draft crashes on X."
                    :bug {:description "Crash on X" :symptom "NPE in draft" :affects {"draft" "draft.clj"}}
                    :options {"fix"  {:description "Fix it in draft.clj" :pick-if "it blocks"}
                              "work" {:description "Work around: avoid X" :pick-if "later" :bug :workaround}
                              "open" {:description "Leave open" :pick-if "not now" :bug :open}}}}})

(defn- with-real-usages
  "Calls (f root dir) in a temp project whose usages/ is simple-made-automated's, its page p's sidecar `sidecar`."
  [sidecar f]
  (let [root (fs/file (fs/create-temp-dir {:prefix "rdf-sma"}))
          dir  (io/file root "ai" "html-channel" "s")]
      (try
        (fs/copy-tree sma-usages (io/file root "usages"))
        (fs/create-dirs dir)
        (spit (io/file dir "p@1.claims.edn") (pr-str sidecar))
        (f root (str dir))
        (finally (fs/delete-tree root)))))

(defn- record-p! [dir answers]
  (draft! dir "p" answers {:by "Ann" :model "M"})
  (session/record-page! dir "p"))

(deftest leave-open-records-into-a-real-bugs-store
  (with-real-usages finding-sidecar
    (fn [_ dir]
      (is (= ["bugs"] (record-p! dir {"f" (a1 "open")}))
          "Leave open should land in simple-made-automated's bugs store")
      (when (fs/exists? (session/store-path dir "bugs"))
        (is (some? (rs/check! (session/store-path dir "bugs"))))))))

(deftest work-around-records-into-a-real-bugs-store
  (with-real-usages finding-sidecar
    (fn [_ dir] (is (= ["bugs" "decisions"] (record-p! dir {"f" (a1 "work")}))))))

(deftest a-fix-records-into-a-real-decisions-store
  (with-real-usages finding-sidecar
    (fn [_ dir] (is (= ["decisions"] (record-p! dir {"f" (a1 "fix")}))))))

(deftest a-confidence-or-condition-the-usage-lacks-is-refused-by-the-draft-naming-it
  (doseq [[id v] [["f-confidence" "HIGH"] ["f-confidence" "sure"] ["condition" "sleepy"] ["condition" "Focused"]]]
    (with-real-usages finding-sidecar   ; a session each: a page's earlier answers stay in its log, as html-channel's do
      (fn [_ dir]
        (let [msg (try (record-p! dir {"f" (a1 "fix") id (a1 v)}) nil (catch Exception e (ex-message e)))]
          (is (and msg (re-find (re-pattern id) msg) (not (re-find #"fit the usage" msg)))
              (str id "=" v ": refused naming " id "? got " (pr-str (some-> msg (subs 0 (min 160 (count msg))))))))))))

(deftest a-new-condition-value-records
  (with-real-usages finding-sidecar
    (fn [_ dir] (is (= ["decisions"] (record-p! dir {"f" (a1 "fix") "condition" (a1 "focused") "f-confidence" (a1 "high")}))))))

(deftest a-re-rating-in-a-two-store-page-replaces-its-basis
  (do
   (let [root (fs/file (fs/create-temp-dir {:prefix "rdf-r6b"}))
        dir  (str (io/file root "ai" "html-channel" "s"))
        sc   (fn [page] (assoc finding-sidecar :page page :proposals {"r" {:store "decisions" :name :s.llm.rating/x}}))
        page! (fn [page answers]
                (spit (io/file dir (str page "@1.claims.edn")) (pr-str (sc page)))
                (draft! dir page answers {:by "Ann" :model "M"})
                (session/record-page! dir page))]
    (try
      (fs/copy-tree sma-usages (io/file root "usages"))
      (fs/create-dirs dir)
      (let [llm (str (io/file root "llm.edn"))]
        (spit llm (pr-str {:entities {"decisions" [{:name :s.llm/x :description "a thing"} {:name :essentiality/essential}]}
                           :claims {"decisions" [{:name :s.llm.rating/x :rdf/subject [:name :s.llm/x]
                                                  :rdf/predicate :rating/essentiality :rdf/object [:name :essentiality/essential]
                                                  :claim/by "M" :claim/origin :llm :claim/at #inst "2026-12-12"
                                                  :claim/basis ["guess"] :rating/confidence :medium}]}}))
        (session/record-llm! dir llm "M"))
      (page! "p1" {"r" (a1 "essentiality/accidental") "r-note" (a1 "first") "r-confidence" (a1 "low") "f" (a1 "fix")})
      (page! "p2" {"r" (a1 "essentiality/essential") "r-confidence" (a1 "low")})
      (is (= ["bugs" "decisions"]
             (page! "p3" {"r" (a1 "essentiality/accidental") "r-note" (a1 "second") "r-confidence" (a1 "low") "f" (a1 "open")})))
      (let [path (session/store-path dir "decisions")
            r    (first (filter #(= :s.llm.rating/x.rated-by-Ann (:name %)) (rs/reifiers path)))]
        (is (= ["second"] (vec (get-in r [:annotations :claim/basis]))))
        (is (some? (rs/check! path))))
      (finally (fs/delete-tree root))))))

(deftest a-bug-left-open-is-closed-by-a-later-pages-fixed
  (with-real-usages finding-sidecar
    (fn [_ dir]
      (record-p! dir {"f" (a1 "open")})
      (let [path (session/store-path dir "bugs")
            affects #(set (rs/q path '[:find [?n ...] :where [?r :rdf/predicate :bug/affects] [?r :rdf/asserted true] [?r :name ?n]]))]
        (is (= #{:s.p.claim/f.affects.draft} (affects)))
        (spit (io/file dir "q@1.claims.edn")
              (pr-str {:page "q" :rev 1 :kind "decisions"
                       :questions {"c" {:description "Bug f: fixed?" :fixes :s.p.bug/f
                                        :options {"fixed" {:description "Fixed: guarded X" :bug :fixed} "no" {}}}}}))
        (draft! dir "q" {"c" (a1 "fixed")} {:by "Ann" :model "M"})
        (is (= ["bugs"] (session/record-page! dir "q")))
        (is (empty? (affects)) "the bug no longer affects the draft")
        (is (= ["Fixed: guarded X"] (rs/q path '[:find [?f ...] :where [?b :name :s.p.bug/f] [?b :bug/fix ?f]])))
        (is (some? (rs/check! path)))))))

;; ---------------------------------------------------------------- promoting a bug

(deftest promoting-a-bug-carries-its-affects-claims
  (with-real-usages finding-sidecar
    (fn [root dir]
      (record-p! dir {"f" (a1 "open")})
      (let [project (str (io/file root "store" "bugs.edn"))
            from    (session/store-path dir "bugs")]
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "bugs.edn")) "t")
        (testing "without its component it's refused, naming it"
          (is (thrown-with-msg? Exception #"s\.component/draft" (session/promote! from project {:s.p.bug/f :crash-on-x}))))
        (session/promote! from project {:s.p.bug/f :crash-on-x :s.component/draft :draft})
        (is (= #{[:crash-on-x.affects.draft :crash-on-x :draft]}
               (rs/q project '[:find ?n ?b ?c :where [?r :rdf/predicate :bug/affects] [?r :rdf/asserted true] [?r :name ?n]
                               [?r :rdf/subject ?bs] [?bs :name ?b] [?r :rdf/object ?cs] [?cs :name ?c]])))
        (is (some? (rs/check! project)))))))

(deftest a-fixed-bug-found-again-reopens-in-a-real-bugs-store
  (with-real-usages finding-sidecar
    (fn [_ dir]
      (record-p! dir {"f" (a1 "open")})
      (let [path  (session/store-path dir "bugs")
            page! (fn [page sc answers]
                    (spit (io/file dir (str page "@1.claims.edn")) (pr-str (assoc sc :page page)))
                    (draft! dir page answers {:by "Ann" :model "M"})
                    (session/record-page! dir page))
            fix   #(set (rs/q path '[:find [?f ...] :where [?b :name :s.p.bug/f] [?b :bug/fix ?f]]))]
        (page! "q" {:rev 1 :kind "decisions"
                    :questions {"c" {:description "Bug f: fixed?" :fixes :s.p.bug/f
                                     :options {"fixed" {:description "Fixed: guarded X" :bug :fixed} "no" {}}}}}
               {"c" (a1 "fixed")})
        (is (= #{"Fixed: guarded X"} (fix)))
        (is (= ["bugs" "decisions"]
               (page! "r" (assoc-in finding-sidecar [:questions "f" :bug] {:recorded :s.p.bug/f :affects {"draft" "draft.clj"}})
                      {"f" (a1 "work")})))
        (is (empty? (fix)) "found again, it's open: its fix is retracted")
        (is (= 1 (count (rs/q path '[:find [?b ...] :where [?b :bug/symptom _]]))) "no second bug")
        (is (some? (rs/check! path)))))))

(deftest a-namespaced-component-keeps-its-namespace-in-the-promoted-claims-name
  (with-real-usages finding-sidecar
    (fn [root dir]
      (record-p! dir {"f" (a1 "open")})
      (let [project (str (io/file root "store" "bugs.edn"))]
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "bugs.edn")) "t")
        (session/promote! (session/store-path dir "bugs") project {:s.p.bug/f :crash-on-x :s.component/draft :rdf/draft})
        (is (= [:crash-on-x.affects.rdf.draft]
               (rs/q project '[:find [?n ...] :where [?r :rdf/predicate :bug/affects] [?r :name ?n]])))))))

(deftest components-whose-plain-names-join-alike-are-refused-naming-them
  (with-real-usages (assoc-in finding-sidecar [:questions "f" :bug :affects] {"x" "one" "y" "two"})
    (fn [root dir]
      (record-p! dir {"f" (a1 "open")})
      (let [project (str (io/file root "store" "bugs.edn"))]
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "bugs.edn")) "t")
        (is (thrown-with-msg? Exception #"Components :a.b/c and :a/b.c give one claim name"
                              (session/promote! (session/store-path dir "bugs") project
                                                {:s.p.bug/f :crash :s.component/x :a/b.c :s.component/y :a.b/c})))))))


(deftest several-picks-and-a-rating-record-into-a-real-decisions-store
  (with-real-usages
    {:page "p" :rev 1 :kind "decisions"
     :questions {"q"   {:description "Which?" :ranked true :options {"x" {} "y" {} "z" {}}}
                 "sev" {:description "How much?" :options {"must" {} "skip" {}} :items {"crash" {} "typo" {}}}}}
    (fn [_ dir]
      (let [store    (session/store-path dir "decisions")
            asserted #(set (rs/q store '[:find [?n ...] :where [?r :rdf/asserted true] [?r :name ?n]]))]
        (is (= ["decisions"] (record-p! dir {"q" (a1 ["y" "x"]) "sev.crash" (a1 "must") "sev-confidence" (a1 "high")})))
        (is (some? (rs/check! store)))
        (is (= #{:s.p.claim/q.y :s.p.claim/q.x :s.p.claim/sev-crash.must} (asserted)))
        (testing "answered again with fewer picks: only the final answer stands"
          (record-p! dir {"q" (a1 ["z"]) "sev.crash" (a1 nil) "sev.typo" (a1 "skip")})
          (is (= #{:s.p.claim/q.z :s.p.claim/sev-typo.skip} (asserted))))))))

(deftest a-condition-changed-partway-records-per-answer
  (with-real-usages
    {:page "p" :rev 1 :kind "decisions" :questions {"q" {:options {"x" {}}} "r" {:options {"x" {}}}}}
    (fn [_ dir]
      (spit (io/file dir "decisions.jsonl")
            (apply str (for [[id v m] [["condition" "tired" 1] ["q" "x" 2] ["ask" {"ask" "ask-1" "anchor" "r"} 3]
                                       ["condition" "distracted" 4] ["r" "x" 5] ["status" "done" 6]
                                       ["condition" "focused" 7]]]   ; after Done: not read
                         (str (json/generate-string {"page" "p" "session" "s" "rev" 1 "id" id "value" v
                                                     "at" (format "2026-12-26T10:%02d:00Z" m)}) "\n"))))
      (is (= [] (:unlisted (session/write-draft! dir "p" {:by "Ann" :model "M"}))))
      (session/record-page! dir "p")
      (is (= {:s.p.claim/q.x :tired :s.p.claim/r.x :distracted}
             (into {} (for [r (rs/reifiers (session/store-path dir "decisions"))]
                        [(:name r) (get-in r [:annotations :claim/condition])])))))))
