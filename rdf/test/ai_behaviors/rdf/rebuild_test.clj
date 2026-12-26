(ns ai-behaviors.rdf.rebuild-test
  "Stores built from the session's logs: a page answered again and recorded again leaves its final answers only
  (the findings of #rdf's test rounds R1–R4, ai/findings.md), a refused write changes nothing,
  and every input kind survives a rebuild."
  (:require [ai-behaviors.rdf.inputs :as inputs]
            [ai-behaviors.rdf.session :as session]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [rdf-star :as rs]))

;; ---------------------------------------------------------------- fixtures

(def ^:private local-usage
  '{:entity  [:map [:claim/resolves [:vector :rdf/ref]] [:rating/essentiality [:vector :rdf/ref]] [:description :string]]
    :reifier [:map
              [:claim/by :string]
              [:claim/origin [:enum :person :llm]]
              [:claim/at inst?]
              [:claim/basis [:vector {:min 1} :string]]
              [:claim/evidence {:optional true} [:vector :string]]
              [:rating/confidence {:optional true} [:enum :low :medium :high]]
              [:claim/alternativeTo {:optional true} :rdf/ref]
              [:claim/rejected {:optional true} :boolean]]})

(def ^:private sma-usages (session/pinned-usages))

(defn- with-session
  "Calls (f root dir) in a temp project, session s; usages: the pinned simple-made-automated's with `real?`,
  else `local-usage` as decisions."
  [real? f]
  (let [root (fs/file (fs/create-temp-dir {:prefix "rdf-rebuild"}))
          dir  (io/file root "ai" "html-channel" "s")]
      (try
        (if real?
          (fs/copy-tree sma-usages (io/file root "usages"))
          (do (io/make-parents (io/file root "usages" "decisions.edn"))
              (spit (io/file root "usages" "decisions.edn") (pr-str local-usage))))
        (fs/create-dirs dir)
        (f (str root) (str dir))
        (finally (fs/delete-tree root)))))

(def ^:private tick (atom 0))
(defn- at [] (str (.plusMillis (java.time.Instant/parse "2026-12-16T00:00:00Z") (swap! tick inc))))

(defn- log-lines! [dir lines]
  (spit (io/file dir "decisions.jsonl") (apply str (for [l lines] (str (json/generate-string l) "\n"))) :append true))

(defn- answer!
  "Logs `answers` ({id value}, nil clears) on revision `rev` of `page`, as html-channel does, and a Done unless `done?` is false."
  ([dir page rev answers] (answer! dir page rev answers true))
  ([dir page rev answers done?]
   (log-lines! dir (concat (for [[id v] (sort-by key answers)] {"page" page "rev" rev "id" id "value" v "at" (at)})
                           (when done? [{"page" page "rev" rev "id" "status" "value" "done" "at" (at)}])))))

(defn- sidecar! [dir page rev sc]
  (spit (io/file dir (str page "@" rev ".claims.edn")) (pr-str (assoc sc :page page :rev rev))))

(defn- page!
  "Writes `page`'s sidecar for `rev`, logs `answers` on it with a Done, drafts and records it.
  `additions`, if given, is the LLM's additions file. Returns record-page's kinds."
  ([dir page rev sc answers] (page! dir page rev sc answers nil))
  ([dir page rev sc answers additions]
   (sidecar! dir page rev sc)
   (answer! dir page rev answers)
   (session/write-draft! dir page {:by "Ann" :model "M"})
   (when additions (spit (session/additions-path dir page) (pr-str additions)))
   (session/record-page! dir page)))

(defn- asserted
  "The triples asserted in the session's store of `kind`; #{} when it has none."
  [dir kind]
  (let [p (session/store-path dir kind)]
    (if (fs/exists? p) (set (for [r (rs/reifiers p) :when (:asserted? r)] (:triple r))) #{})))

(defn- fixes [dir bug]
  (let [p (session/store-path dir "bugs")]
    (if (fs/exists? p) (set (rs/q p '[:find [?f ...] :in $ ?n :where [?b :name ?n] [?b :bug/fix ?f]] bug)) #{})))

(defn- view
  "Every reifier of every store, as rdf-star gives it: what two builds of one log must agree on."
  [dir]
  (into {} (for [k ["decisions" "bugs" "assumptions"] :let [p (session/store-path dir k)] :when (fs/exists? p)]
             [k (set (rs/reifiers p))])))

(defn- files
  "The session's rdf/ files and their bytes: what a refused write must leave as it was."
  [dir]
  (into {} (for [f (fs/glob (io/file dir "rdf") "**") :when (fs/regular-file? f)
                 :when (not (re-find #"(\.lock|\.draft\.edn|\.additions\.edn)$" (str f)))]
             [(str f) (slurp (fs/file f))])))

(def ^:private plain {:kind "decisions" :questions {"x" {:description "Pick" :options {"a" {:description "A"} "b" {:description "B"}}}}})

(def ^:private finding
  {:kind "decisions"
   :questions {"f" {:description "Bug: the draft crashes on X."
                    :bug {:description "Crash on X" :symptom "NPE in draft" :affects {"draft" "draft.clj"}}
                    :options {"fix"  {:description "Fix it in draft.clj"}
                              "work" {:description "Work around: avoid X" :bug :workaround}
                              "open" {:description "Leave open" :bug :open}}}}})

(defn- fixed? [bug]
  {:kind "decisions"
   :questions {"c" {:description "Fixed?" :fixes bug
                    :options {"fixed" {:description "Fixed: guarded X" :bug :fixed} "no" {:description "Not yet"}}}}})

(def ^:private affects-draft [:s.a.bug/f :bug/affects :s.component/draft])

;; ---------------------------------------------------------------- R1: an answer moving between stores

(deftest r1-open-then-fix-leaves-only-the-fix
  (with-session true
    (fn [_ dir]
      (page! dir "p" 1 finding {"f" "open"})
      (is (contains? (asserted dir "bugs") [:s.p/f :claim/resolves :s.p/f.open]))
      (page! dir "p" 2 finding {"f" "fix"})
      (is (= #{[:s.p/f :claim/resolves :s.p/f.fix]} (asserted dir "decisions")))
      (is (empty? (asserted dir "bugs")) "the bug the earlier answer left open is no longer recorded"))))

(deftest r1-open-then-work-records-the-workaround-not-a-merge
  (with-session true
    (fn [_ dir]
      (page! dir "p" 1 finding {"f" "open"})
      (is (= ["bugs" "decisions"] (page! dir "p" 2 finding {"f" "work"})))
      (is (= #{[:s.p/f :claim/resolves :s.p/f.work]} (asserted dir "decisions")))
      (is (not (contains? (asserted dir "bugs") [:s.p/f :claim/resolves :s.p/f.open]))))))

;; ---------------------------------------------------------------- R2: a re-record with a note-only answer

(def ^:private note-page
  {:kind "decisions" :questions {"x" {:options {"a" {} "b" {}}} "g" {:description "Format?" :options {"a" {}}}}})

(def ^:private g-other
  {:entities {"decisions" [{:name :s.p/g.other :description "A log file"}]}
   :claims   {"decisions" [{:name :s.p.claim/g.other :rdf/subject [:name :s.p/g] :rdf/predicate :claim/resolves
                            :rdf/object [:name :s.p/g.other] :claim/by "M" :claim/origin :llm
                            :claim/at #inst "2026-12-16" :claim/basis ["The note: a log file."]}]}})

(deftest r2-a-page-with-a-note-only-answer-records-again
  (with-session false
    (fn [_ dir]
      (page! dir "p" 1 note-page {"x" "a" "g-note" "a log file"} g-other)
      (is (contains? (asserted dir "decisions") [:s.p/x :claim/resolves :s.p/x.a]))
      (testing "recorded again with its additions rewritten: no names merge, the addition stands once"
        (is (= ["decisions"] (page! dir "p" 2 note-page {"x" "b"} g-other)))
        (is (= #{[:s.p/x :claim/resolves :s.p/x.b]} (asserted dir "decisions")))
        (is (= 1 (count (filter #(= :s.p.claim/g.other (:name %)) (rs/reifiers (session/store-path dir "decisions")))))))
      (testing "recorded again without them: the addition written for the earlier recording isn't applied"
        (page! dir "p" 3 note-page {"x" "b"})
        (is (not-any? #(= :s.p.claim/g.other (:name %)) (rs/reifiers (session/store-path dir "decisions"))))))))

;; ---------------------------------------------------------------- R3: an answer taken back

(deftest r3-an-option-replaced-cleared-or-made-moot-stands-no-more
  (doseq [[case later] [["a free value" {"x" "something else"}]
                        ["cleared"      {"x" nil}]
                        ["moot"         {"moot" {"x" "you ruled it out"}}]]]
    (with-session false
      (fn [_ dir]
        (page! dir "p" 1 plain {"x" "a"})
        (page! dir "p" 2 plain later)
        (is (empty? (asserted dir "decisions")) case)))))

;; ---------------------------------------------------------------- R4: what an answer did to a bug elsewhere

(deftest r4-fixed-then-not-yet-leaves-the-bug-open
  (with-session true
    (fn [_ dir]
      (page! dir "a" 1 finding {"f" "open"})
      (page! dir "q" 1 (fixed? :s.a.bug/f) {"c" "fixed"})
      (is (not (contains? (asserted dir "bugs") affects-draft)))
      (page! dir "q" 2 (fixed? :s.a.bug/f) {"c" "no"})
      (is (contains? (asserted dir "bugs") affects-draft))
      (is (empty? (fixes dir :s.a.bug/f)))
      (is (= #{[:s.q/c :claim/resolves :s.q/c.no]} (asserted dir "decisions"))))))

(deftest r4-fixed-then-cleared-leaves-the-bug-open
  (with-session true
    (fn [_ dir]
      (page! dir "a" 1 finding {"f" "open"})
      (page! dir "q" 1 (fixed? :s.a.bug/f) {"c" "fixed"})
      (page! dir "q" 2 (fixed? :s.a.bug/f) {"c" nil})
      (is (contains? (asserted dir "bugs") affects-draft))
      (is (empty? (fixes dir :s.a.bug/f))))))

(deftest r4-a-reopening-cleared-leaves-the-bug-fixed
  (with-session true
    (fn [_ dir]
      (page! dir "a" 1 finding {"f" "open"})
      (page! dir "q" 1 (fixed? :s.a.bug/f) {"c" "fixed"})
      (let [again (assoc-in finding [:questions "f" :bug] {:recorded :s.a.bug/f :affects {"draft" "draft.clj"}})]
        (page! dir "r" 1 again {"f" "open"})
        (is (empty? (fixes dir :s.a.bug/f)) "reopened")
        (page! dir "r" 2 again {"f" nil}))
      (is (= #{"Fixed: guarded X"} (fixes dir :s.a.bug/f)))
      (is (not (contains? (asserted dir "bugs") affects-draft))))))

(def ^:private llm-claims
  {:entities {"decisions" [{:name :s.llm/q} {:name :s.llm/q.x}]}
   :claims   {"decisions" [{:name :s.llm.claim/q.x :rdf/subject [:name :s.llm/q] :rdf/predicate :claim/resolves
                            :rdf/object [:name :s.llm/q.x] :claim/by "M" :claim/origin :llm
                            :claim/at #inst "2026-12-11" :claim/basis ["x"]}]}})

(defn- record-llm! [root dir]
  (let [f (str (io/file root "llm-1.edn"))]
    (spit f (pr-str llm-claims))
    (session/record-llm! dir f "M")
    f))

(deftest r4-a-proposal-confirmed-then-cleared-is-no-longer-confirmed
  (with-session false
    (fn [root dir]
      (record-llm! root dir)
      (let [sc {:kind "decisions" :proposals {"c" {:store "decisions" :name :s.llm.claim/q.x}}}]
        (page! dir "p" 1 sc {"c" "confirm"})
        (is (some #(= :s.llm.claim/q.x.confirmed-by-Ann (:name %)) (rs/reifiers (session/store-path dir "decisions"))))
        (page! dir "p" 2 sc {"c" nil})
        (is (not-any? #(= :s.llm.claim/q.x.confirmed-by-Ann (:name %)) (rs/reifiers (session/store-path dir "decisions"))))))))

;; ---------------------------------------------------------------- refusals

(deftest a-re-answer-that-orphans-a-later-pages-bug-act-is-refused-changing-nothing
  (with-session true
    (fn [_ dir]
      (page! dir "a" 1 finding {"f" "open"})
      (page! dir "b" 1 (fixed? :s.a.bug/f) {"c" "fixed"})
      (let [before (files dir)]
        (is (thrown-with-msg? Exception #"record-page b .*:s\.a\.bug/f"
                              (page! dir "a" 2 finding {"f" "fix"})))
        (is (= before (files dir)) "log, kept files and stores as they were")
        (is (= 2 (count (inputs/read-log dir))))))))

(deftest a-session-with-stores-but-no-log-is-refused-by-name
  (with-session false
    (fn [root dir]
      (let [p (session/store-path dir "decisions")]
        (io/make-parents p)
        (rs/init! p (str (io/file root "usages" "decisions.edn")) "t")
        (rs/record! p [{:name :s.p/old}] "t"))
      (sidecar! dir "p" 1 plain)
      (answer! dir "p" 1 {"x" "a"})
      (is (thrown-with-msg? Exception #"has stores but no .*inputs\.jsonl" (session/write-draft! dir "p" {:by "Ann" :model "M"}))))))

;; ---------------------------------------------------------------- the logs

(deftest the-input-log-only-grows
  (with-session false
    (fn [root dir]
      (record-llm! root dir)
      (let [l1 (slurp (inputs/log-path dir))]
        (page! dir "p" 1 plain {"x" "a"})
        (let [l2 (slurp (inputs/log-path dir))]
          (is (.startsWith l2 l1))
          (page! dir "q" 1 plain {"x" "b"})
          (is (.startsWith (slurp (inputs/log-path dir)) l2))
          (is (= [1 2 3] (map :n (inputs/read-log dir)))))))))

(defn- llm-claim? [dir] (some #(= :s.llm.claim/q.x (:name %)) (rs/reifiers (session/store-path dir "decisions"))))

(deftest a-build-reads-kept-files-not-the-originals
  (with-session false
    (fn [root dir]
      (let [f (record-llm! root dir)]
        (spit f (pr-str {:entities {} :claims {}}))
        (page! dir "p" 1 plain {"x" "a"})
        (is (llm-claim? dir) "edited original ignored")
        (fs/delete f)
        (fs/delete (session/draft-path dir "p"))
        (is (= ["decisions"] (session/rebuild! dir)) "original and draft gone, the build stands")
        (is (llm-claim? dir))))))

(deftest an-answer-after-the-last-done-waits-for-the-next
  (with-session false
    (fn [_ dir]
      (page! dir "p" 1 plain {"x" "a"})
      (sidecar! dir "p" 2 plain)
      (answer! dir "p" 2 {"x" "b"} false)
      (session/rebuild! dir)
      (is (= #{[:s.p/x :claim/resolves :s.p/x.a]} (asserted dir "decisions"))))))

(deftest two-builds-of-one-log-agree
  (with-session false
    (fn [root dir]
      (record-llm! root dir)
      (page! dir "p" 1 plain {"x" "a"})
      (session/confirm! (session/store-path dir "decisions") :s.p.claim/x.b {:by "Bob" :model "M" :basis "b too"})
      (let [v (view dir)]
        (session/rebuild! dir)
        (is (= v (view dir)))))))

(deftest a-re-recorded-page-drafts-no-updates-of-its-own
  (with-session false
    (fn [_ dir]
      (page! dir "p" 1 plain {"x" "a"})
      (sidecar! dir "p" 2 plain)
      (answer! dir "p" 2 {"x" "b"})
      (let [d (session/write-draft! dir "p" {:by "Ann" :model "M"})]
        (is (empty? (:updates d)))
        (session/record-page! dir "p")
        (is (= (set (for [c (get-in d [:claims "decisions"]) :when (:rdf/asserted c)] (:name c)))
               (set (for [r (rs/reifiers (session/store-path dir "decisions")) :when (:asserted? r)] (:name r))))
            "the draft is what the build recorded")))))

(deftest every-input-kind-survives-a-rebuild
  (with-session false
    (fn [root dir]
      (record-llm! root dir)
      (page! dir "p" 1 plain {"x" "a"})
      (let [path (session/store-path dir "decisions")
            f    (str (io/file root "review.edn"))]
        (session/confirm! path :s.llm.claim/q.x {:by "Ann" :model "M" :basis "said so in chat"})
        (spit f (pr-str [{:name :s.p.claim/x.b :rdf/asserted false}]))
        (session/record-entries! path f "M")
        (is (= ["record-llm" "record-page" "confirm" "record"] (map :cmd (inputs/read-log dir))))
        (session/record-page! dir "p")
        (testing "a later write rebuilds them all"
          (is (some #(= :s.llm.claim/q.x.confirmed-by-Ann (:name %)) (rs/reifiers path))))
        (let [v (view dir)]
          (session/rebuild! dir)
          (is (= v (view dir))))))))

(deftest a-project-store-confirmation-logs-nothing
  (with-session false
    (fn [root dir]
      (page! dir "p" 1 plain {"x" "a"})
      (let [project (str (io/file root "store" "decisions.edn"))]
        (io/make-parents project)
        (rs/init! project (str (io/file root "usages" "decisions.edn")) "t")
        (session/promote! (session/store-path dir "decisions") project {:s.p/x :x :s.p/x.a :a :s.p.claim/x.a :claim/a})
        (session/confirm! project :claim/a {:by "Ann" :model "M" :basis "ok"})
        (is (= 1 (count (inputs/read-log dir))))
        (testing "and the session's stores can't be written in place"
          (is (thrown-with-msg? Exception #"session's store"
                                (session/write-stores! {(session/store-path dir "decisions") [{:name :s.p/z}]} {}))))))))

(deftest a-seven-input-session-builds-in-ten-seconds
  (with-session false
    (fn [root dir]
      (record-llm! root dir)
      (doseq [p ["p1" "p2" "p3" "p4" "p5" "p6"]] (page! dir p 1 plain {"x" "a"}))
      (let [t0 (System/currentTimeMillis)]
        (session/rebuild! dir)
        (is (< (- (System/currentTimeMillis) t0) 10000))))))

;; ---------------------------------------------------------------- R5 fixes

(deftest later-sidecar-a-revision-written-after-recording-leaves-the-recorded-page-as-it-was
  (with-session false
    (fn [_ dir]
      (page! dir "p" 1 plain {"x" "a"})
      (sidecar! dir "p" 2 {:kind "decisions" :questions {"y" {:options {"c" {}}}}})   ; no Done on it yet
      (page! dir "q" 1 plain {"x" "b"})
      (is (contains? (asserted dir "decisions") [:s.p/x :claim/resolves :s.p/x.a]))
      (testing "the build reads the sidecars kept with the record, not the session's"
        (fs/delete (io/file dir "p@1.claims.edn"))
        (session/rebuild! dir)
        (is (contains? (asserted dir "decisions") [:s.p/x :claim/resolves :s.p/x.a]))
        (is (= ["1-p@1.claims.edn"] (:sidecars (first (inputs/read-log dir)))))))))

(def ^:private llm-rating
  {:entities {"decisions" [{:name :s.llm/q :description "q"} {:name :essentiality/essential}]}
   :claims {"decisions" [{:name :s.llm.rating/q :rdf/subject [:name :s.llm/q] :rdf/predicate :rating/essentiality
                          :rdf/object [:name :essentiality/essential] :claim/by "M" :claim/origin :llm
                          :claim/at #inst "2026-12-12" :claim/basis ["guess"] :rating/confidence :medium}]}})

(deftest rating-order-the-persons-latest-answer-stands-whatever-page-it-was-on
  (with-session false
    (fn [root dir]
      (let [f  (str (io/file root "llm.edn"))
            sc {:kind "decisions" :proposals {"r" {:store "decisions" :name :s.llm.rating/q}}}
            standing #(set (for [r (rs/reifiers (session/store-path dir "decisions"))
                                 :when (and (:asserted? r) (re-find #"by-Ann" (str (:name r))))]
                             (:triple r)))]
        (spit f (pr-str llm-rating))
        (session/record-llm! dir f "M")
        (page! dir "p" 1 sc {"r" "essentiality/accidental" "r-confidence" "low"})
        (page! dir "q" 1 sc {"r" "essentiality/essential" "r-confidence" "low"})
        (is (= #{[:s.llm/q :rating/essentiality :essentiality/essential]} (standing)))
        (page! dir "p" 2 sc {"r" "essentiality/accidental" "r-confidence" "high"})
        (is (= #{[:s.llm/q :rating/essentiality :essentiality/accidental]} (standing)) "p's re-answer is the latest")
        (is (some #(= :s.llm.rating/q.confirmed-by-Ann (:name %)) (rs/reifiers (session/store-path dir "decisions")))
            "q's answer stays recorded, superseded")
        (is (some? (rs/check! (session/store-path dir "decisions"))))))))

(def ^:private xz {:kind "decisions" :questions {"x" {:options {"a" {} "b" {}}} "z" {:options {"k" {}}}}})

(deftest curate-input-orphaned-a-withdrawn-review-entry-lets-the-page-record
  (with-session false
    (fn [root dir]
      (page! dir "p" 1 xz {"x" "a" "z" "k"})
      (let [f (str (io/file root "r.edn"))]
        (spit f (pr-str [{:name :s.p.claim/z.k :rdf/asserted false}]))
        (session/record-entries! (session/store-path dir "decisions") f "M"))
      (is (thrown-with-msg? Exception #"record .*\(input 2\).*withdraw .* 2"
                            (page! dir "p" 2 xz {"x" "b" "z" nil})))
      (testing "only a confirm or record can be withdrawn, once"
        (is (thrown-with-msg? Exception #"is record-page" (session/withdraw! dir 1)))
        (is (thrown-with-msg? Exception #"isn't in the log" (session/withdraw! dir 9))))
      (session/withdraw! dir 2)
      (is (thrown-with-msg? Exception #"withdrawn already" (session/withdraw! dir 2)))
      (session/record-page! dir "p")
      (is (= #{[:s.p/x :claim/resolves :s.p/x.b]} (asserted dir "decisions")))
      (is (= ["record-page" "record" "withdraw" "record-page"] (map :cmd (inputs/read-log dir)))))))

;; ---------------------------------------------------------------- R6 fixes

(deftest by-on-re-record-another-person-is-refused-naming-the-first
  (with-session false
    (fn [_ dir]
      (sidecar! dir "p" 1 plain) (answer! dir "p" 1 {"x" "a"} true)
      (session/write-draft! dir "p" {:by "Ann" :model "M"}) (session/record-page! dir "p")
      (let [before (files dir)]
        (sidecar! dir "p" 2 plain) (answer! dir "p" 2 {"x" "b"} true)
        (is (thrown-with-msg? Exception #"record-page p \(input 2\): p was recorded by Ann, not Bob"
                              (session/write-draft! dir "p" {:by "Bob" :model "M"}))
            "refused at draft, before the LLM writes additions")
        (testing "and at record-page, for a draft file written otherwise"
          (spit (session/draft-path dir "p") (pr-str {:by "Bob" :model "M" :done-at (inputs/last-done dir "p")}))
          (is (thrown-with-msg? Exception #"record-page p \(input 2\): p was recorded by Ann, not Bob"
                                (session/record-page! dir "p"))))
        (is (= #{[:s.p/x :claim/resolves :s.p/x.a]} (asserted dir "decisions")))
        (is (= 1 (count (inputs/read-log dir))))
        (is (= before (files dir))))
      (testing "the same person re-records"
        (session/write-draft! dir "p" {:by "Ann" :model "M"}) (session/record-page! dir "p")
        (is (= #{[:s.p/x :claim/resolves :s.p/x.b]} (asserted dir "decisions")))))))

(deftest dotted-kind-a-kind-outside-the-file-name-pattern-is-refused-logging-nothing
  (with-session false
    (fn [_ dir]
      (doseq [k ["decisions.v2" "Decisions" "a b"]]
        (is (thrown-with-msg? Exception #"Store kind .* isn't \[a-z0-9_-\]\+"
                              (page! dir (str "p" (count k)) 1 (assoc plain :kind k) {"x" "a"}))
            k))
      (is (empty? (inputs/read-log dir)))
      (is (not (fs/exists? (io/file dir "rdf" "decisions.v2.edn")))))))

;; ---------------------------------------------------------------- the pinned vocabulary

(deftest a-project-without-usages-uses-the-pinned-ones
  (let [root (str (fs/create-temp-dir {:prefix "rdf-pin"}))]
    (try
      (let [path (session/usage-path root "decisions")]
        (is (re-find #"/simple-made-automated/[0-9a-f]{40}/usages/decisions\.edn$" path)
            "resolved inside the pinned commit, not another decisions.edn on the classpath")
        (testing "its :include files resolve beside it: a store builds"
          (let [store (str (io/file root "d.edn"))]
            (rs/init! store path "t")
            (is (some? (rs/check! store))))))
      (finally (fs/delete-tree root)))))

(deftest a-project-s-own-usages-win
  (with-session false
    (fn [root _] (is (= (str (io/file root "usages" "decisions.edn")) (session/usage-path root "decisions"))))))

(deftest an-unknown-kind-names-both-places
  (let [msg (try (session/usage-path "/nonexistent" "nokind") nil (catch Exception e (ex-message e)))]
    (is (and msg (re-find #"/nonexistent/usages/nokind\.edn" msg)
             (re-find #"pinned simple-made-automated's .*/usages/nokind\.edn" msg))
        (pr-str msg))))

(defn- usage-of
  "The usage file a store of `kind` names, resolved against the store's directory."
  [dir kind]
  (let [p (session/store-path dir kind)]
    (str (fs/canonicalize (io/file (str (fs/parent p)) (:usage (clojure.edn/read-string {:readers {'inst identity}} (slurp p))))))))

(deftest a-rebuild-re-points-each-store-s-usage
  (with-session true
    (fn [root dir]
      (page! dir "p" 1 finding {"f" "fix"})
      (is (= (str (fs/canonicalize (io/file root "usages" "decisions.edn"))) (usage-of dir "decisions")))
      (fs/delete-tree (io/file root "usages"))
      (session/rebuild! dir)
      (is (= (str (fs/canonicalize (io/file (session/pinned-usages) "decisions.edn"))) (usage-of dir "decisions"))
          "once the project's own usages are gone, the next build names the pinned one"))))
