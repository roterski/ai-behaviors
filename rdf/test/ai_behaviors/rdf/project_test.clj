(ns ai-behaviors.rdf.project-test
  "A project's own stores outside simple-made-automated: init, unconfirmed, check; and a choice settled in chat."
  (:require [ai-behaviors.rdf.project :as project]
            [ai-behaviors.rdf.session :as session]
            [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [rdf-star :as rs]))

(defn- with-repo
  "Calls (f top) in a fresh git repository, run from inside it as the CLI is; `setup` (top) runs first."
  ([f] (with-repo (fn [_]) f))
  ([setup f]
   (let [top (str (fs/canonicalize (fs/create-temp-dir {:prefix "rdf-project"})))]
     (try
       (shell {:dir top :out :string} "git" "init" "-q")
       (setup top)
       (f top)
       (finally (fs/delete-tree top))))))

(defn- files [top]
  (into (sorted-map) (for [f (fs/glob top "**") :when (and (fs/regular-file? f) (not (str/includes? (str f) "/.git/")))]
                       [(str (fs/relativize top f)) (slurp (str f))])))

(defn- usage-of [store] (:usage (edn/read-string {:readers {'inst identity}} (slurp store))))

(defn- git-add! [top] (shell {:dir top :out :string} "git" "add" "-A"))

(defn- check-in
  "`ai-behaviors-rdf check` run inside `top`, as a user runs it: its exit code."
  [top]
  (:exit (shell {:dir top :out :string :err :string :continue true}
                "bb" "--config" (str (fs/absolutize "bb.edn")) "-m" "ai-behaviors.rdf.cli" "check")))

(deftest init-creates-the-four-stores-inside-the-repo
  (with-repo
    (fn [top]
      (let [created (project/init! top)]
        (is (= (set (for [k project/kinds] (project/store-path top k))) (set (filter #(str/ends-with? % "s.edn") (filter #(str/includes? % "/store/rdf/") created))))
            "a store per kind")
        (doseq [k project/kinds]
          (is (= (str "../../usages/" k ".edn") (usage-of (project/store-path top k)))
              (str k ": names the usage inside the project, not the pin")))
        (is (= (mapv #(str "rdf/" % ".edn") project/kinds) (:compose (edn/read-string (slurp (project/root-path top))))))
        (is (fs/exists? (io/file top "usages" "rating.edn")) "the pinned usages/ copied whole, includes and all")
        (is (str/includes? (slurp (io/file top ".gitignore")) "store/**/*.lock"))
        (git-add! top)
        (is (zero? (check-in top)) "check passes on the fresh stores")))))

(deftest init-keeps-a-project-s-own-usages
  (with-repo
    (fn [top]
      (fs/copy-tree (session/pinned-usages) (io/file top "usages"))
      (spit (io/file top "usages" "decisions.edn") (str (slurp (io/file top "usages" "decisions.edn")) "\n;; ours\n"))
      (let [before (get (files top) "usages/decisions.edn")]
        (project/init! top ["decisions"])
        (is (= before (get (files top) "usages/decisions.edn")) "its usages/ is used as is")
        (is (= ["rdf/decisions.edn"] (:compose (edn/read-string (slurp (project/root-path top))))))))))

(deftest init-refuses-writing-nothing
  (testing "an existing store, an invalid name, a kind with no usage: each named"
    (with-repo
      (fn [top]
        (project/init! top ["bugs"])
        (let [before (files top)
              msg    (try (project/init! top ["decisions" "bugs" "Bad.kind" "nokind"]) nil (catch Exception e (ex-message e)))]
          (is (and msg (re-find #"bugs\.edn exists" msg) (re-find #"Bad\.kind" msg) (re-find #"no usage for nokind" msg)) (pr-str msg))
          (is (= before (files top)) "nothing written")))))
  (testing "a failure after the first write takes back what was written"
    (with-repo
      (fn [top]
        (fs/copy-tree (session/pinned-usages) (io/file top "usages"))
        (spit (io/file top "usages" "requirements.edn") "{:registry {:x [:map")   ; unreadable: fails at its rs/init!
        (let [before (files top)]
          (is (thrown? Exception (project/init! top ["decisions" "requirements"])))
          (is (= before (files top)) "decisions' store, the root and .gitignore are gone again"))))))

(deftest init-adds-to-an-existing-root-composition
  (with-repo
    (fn [top]
      (project/init! top ["decisions"])
      (project/init! top ["bugs"])
      (is (= ["rdf/decisions.edn" "rdf/bugs.edn"] (:compose (edn/read-string (slurp (project/root-path top))))))
      (is (str/starts-with? (slurp (project/root-path top)) ";; The root composition") "its comment kept")
      (is (= 1 (count (re-seq #"store/\*\*/\*\.lock" (slurp (io/file top ".gitignore"))))) "the ignore line once"))))

(def ^:private llm-choice
  {:entities {"decisions" [{:name :s.llm/db} {:name :s.llm/db.postgres}]}
   :claims   {"decisions" [{:name :s.llm.claim/db.postgres :rdf/subject [:name :s.llm/db] :rdf/predicate :claim/resolves
                            :rdf/object [:name :s.llm/db.postgres] :claim/by "M" :claim/origin :llm
                            :claim/at #inst "2026-12-18" :claim/basis ["The user chose Postgres in chat."]}]}})

(deftest check-fails-a-broken-store-and-needs-init
  (with-repo
    (fn [top]
      (is (thrown-with-msg? Exception #"run ai-behaviors-rdf init" (project/check top)))
      (project/init! top ["bugs"])
      (let [p (project/store-path top "bugs") s (slurp p) i (.lastIndexOf s "]}")]
        (spit p (str (subs s 0 i) " {:tx {:at #inst \"2026-12-18T00:00:00.000-00:00\", :by \"x\"}, :entities [{:name :zz, :nope/x 1}]}\n" (subs s i))))
      (let [{:keys [exit err]} (shell {:dir top :out :string :err :string :continue true}
                                      "bb" "--config" (str (fs/absolutize "bb.edn")) "-m" "ai-behaviors.rdf.cli" "check")]
        (is (= 1 exit) "a broken store fails check before it is staged")
        (is (= 1 (count (str/split-lines (str/trim err)))) "reported once")
        (is (str/includes? err "store/root.compose.edn") "under its root"))
      (git-add! top)
      (is (pos? (check-in top)) "and after"))))

(deftest a-lone-unstaged-store-is-checked-alone
  (with-repo
    (fn [top]
      (project/init! top ["bugs"])
      (fs/delete (project/root-path top))
      (is (= {:roots [] :lone ["store/rdf/bugs.edn"]} (project/untracked-stores top)) "no root above: lone")
      (let [p (project/store-path top "bugs") s (slurp p) i (.lastIndexOf s "]}")]
        (spit p (str (subs s 0 i) " {:tx {:at #inst \"2026-12-18T00:00:00.000-00:00\", :by \"x\"}, :entities [{:name :zz, :nope/x 1}]}\n" (subs s i))))
      (is (pos? (check-in top))))))

(deftest check-resolves-claims-tags-against-unstaged-stores
  (with-repo
    (fn [top]
      (let [dir (str (io/file top "ai" "html-channel" "s"))
            f   (str (io/file top "llm-1.edn"))
            renames (str (io/file top "renames.edn"))]
        (fs/create-dirs dir)
        (spit f (pr-str llm-choice))
        (session/record-llm! dir f "M")
        (project/init! top ["decisions"])
        (spit renames (pr-str {:s.llm/db :db :s.llm/db.postgres :db.postgres :s.llm.claim/db.postgres :db.chosen}))
        (session/promote! (session/store-path dir "decisions") (project/store-path top "decisions") (edn/read-string (slurp renames)))
        (fs/create-dirs (io/file top "test"))
        (spit (io/file top "test" "db_test.clj") "(ns db-test)\n(deftest ^{:claims #{:db.chosen}} uses-postgres)\n")
        (is (zero? (check-in top)) "a tag naming a promoted claim resolves with nothing staged")
        (spit (io/file top "test" "db_test.clj") "(ns db-test)\n(deftest ^{:claims #{:db.nope}} uses-postgres)\n")
        (is (pos? (check-in top)) "a tag naming nothing fails")))))

(deftest a-choice-settled-in-chat-is-the-user-s-in-their-words
  (with-repo
    (fn [top]
      (let [dir (str (io/file top "ai" "html-channel" "s"))
            f   (str (io/file top "llm-1.edn"))
            store (session/store-path dir "decisions")]
        (fs/create-dirs dir)
        (spit f (pr-str llm-choice))
        (session/record-llm! dir f "M")
        (testing "before the confirmation, unconfirmed lists it, with no usages/ in the project (the pinned rating axes)"
          (is (= [:s.llm.claim/db.postgres] (map :name (project/unconfirmed top store)))))
        (session/confirm! store :s.llm.claim/db.postgres {:by "Ann" :model "M" :basis "let's go with postgres"})
        (let [c (get-in (into {} (map (juxt :name identity)) (rs/reifiers store))
                        [:s.llm.claim/db.postgres.confirmed-by-Ann :annotations])]
          (is (= :person (:claim/origin c)))
          (is (= ["let's go with postgres"] (:claim/basis c)) "their words, verbatim, as the basis")
          (is (= ["Confirmed in chat, reported by M"] (:claim/evidence c))))
        (is (empty? (project/unconfirmed top store)) "settled")))))

(deftest init-adds-to-a-root-keeping-its-comments
  (with-repo
    (fn [top]
      (project/init! top ["decisions"])
      (let [text ";; Our stores.\n{:compose [\"rdf/decisions.edn\"   ; decisions since 2025, see ADR-7\n           ]}\n;; bugs live elsewhere\n"]
        (spit (project/root-path top) text)
        (project/init! top ["bugs"])
        (let [after (slurp (project/root-path top))]
          (is (= ["rdf/decisions.edn" "rdf/bugs.edn"] (:compose (edn/read-string after))))
          (doseq [c ["; decisions since 2025, see ADR-7" ";; bugs live elsewhere" ";; Our stores."]]
            (is (str/includes? after c) c))
          (is (= (str/replace after #"\s+" "") (str/replace (str/replace text "]}" "\"rdf/bugs.edn\"]}") #"\s+" ""))
              "only the new path is added"))))))

(deftest init-refuses-a-root-it-can-t-add-to
  (with-repo
    (fn [top]
      (project/init! top ["decisions"])
      (spit (project/root-path top) "{:other 1}\n")
      (let [before (files top)]
        (is (thrown-with-msg? Exception #"by hand|Not a composition" (project/init! top ["bugs"])))
        (is (= before (files top)) "bugs' store taken back, the root unchanged")))))
