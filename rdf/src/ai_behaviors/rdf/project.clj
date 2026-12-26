(ns ai-behaviors.rdf.project
  "A project's own stores, outside sessions, laid out as simple-made-automated's: store/rdf/<kind>.edn under
  store/root.compose.edn, speaking the project's usages/. init creates them; unconfirmed and check run
  simple-made-automated's own checks (checks/, pinned with its usages) on them.
  Load the Datahike pod before requiring this ns: the checks need it at load."
  (:require [ai-behaviors.rdf.session :as session]
            [babashka.fs :as fs]
            [babashka.process :refer [shell]]
            [claims]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [convention-check :as cc]
            [edamame.core :as edamame]
            [rdf-star :as rs]
            [revision-checked :as revision]
            [unconfirmed :as uc]))

(def kinds "The kinds #rdf records, each a store init creates when none is named." ["decisions" "assumptions" "requirements" "bugs"])

(defn git-top
  "The top of the git working tree `dir` is in. Throws when it is in none."
  [dir]
  (let [{:keys [exit out]} (shell {:dir (str dir) :out :string :err :string :continue true} "git" "rev-parse" "--show-toplevel")]
    (if (zero? exit)
      (str/trim out)
      (throw (ex-info (str dir " isn't in a git working tree") {:dir (str dir)})))))

(defn store-path [top kind] (str (io/file top "store" "rdf" (str kind ".edn"))))
(defn root-path [top] (str (io/file top "store" "root.compose.edn")))

(def ^:private root-header
  ";; The root composition of this project's stores: they replay together as one log into one database,
;; so a store may reference what another defines. Written by ai-behaviors-rdf init.
")

(defn- compose-text
  "store/root.compose.edn's text listing `paths` (from store/). An existing file `old-text` keeps every character:
  the paths it lacks go in before :compose's closing bracket, one per line.
  Post (else throws): the text reads back as {:compose paths} with the old file's other keys."
  [old-text paths]
  (if-not old-text
    (str root-header "{:compose [" (str/join "\n           " (map pr-str paths)) "]}\n")
    (let [old-root (edn/read-string old-text)
          added    (remove (set (:compose old-root)) paths)
          {:keys [end-row end-col]} (meta (:compose (edamame/parse-string old-text {:all true})))
          _        (when-not end-row
                     (throw (ex-info "store/root.compose.edn has no :compose vector to add to: add the paths by hand"
                                     {:paths (vec added)})))
          bracket  (+ (reduce + (map #(inc (count %)) (take (dec end-row) (str/split old-text #"\n" -1)))) (- end-col 2))
          text     (str (subs old-text 0 bracket) (apply str (map #(str "\n           " (pr-str %)) added)) (subs old-text bracket))]
      (when-not (= (assoc old-root :compose (vec paths)) (edn/read-string text))
        (throw (ex-info (str "store/root.compose.edn: adding " (str/join ", " added) " wouldn't read back as intended: "
                             "add them by hand") {:paths (vec added)})))
      text)))

(defn- refusals
  "Why init of `kinds` at `top` can't go ahead: an existing store, an invalid kind name, or a kind with no usage
  (the project's usages/, when it has that folder; else the pinned one, which init copies)."
  [top kinds own-usages?]
  (concat
   (for [k kinds :when (not (re-matches #"[a-z0-9_-]+" k))] (str "kind " (pr-str k) " isn't [a-z0-9_-]+"))
   (for [k kinds :when (fs/exists? (store-path top k))] (str (store-path top k) " exists"))
   (for [k kinds
         :let [u (if own-usages? (io/file top "usages" (str k ".edn")) (some-> (session/pinned-usages) (io/file (str k ".edn"))))]
         :when (not (and u (fs/exists? u)))]
     (str "no usage for " k (if own-usages? (str " in " (io/file top "usages")) " in the pinned simple-made-automated")))))

(def ^:private lock-ignore "The stores' write locks, which git shouldn't track, as simple-made-automated ignores them." "store/**/*.lock")

(defn init!
  "Creates the stores of `kinds` (default `kinds`) in the project whose git top is `top`: store/rdf/<kind>.edn,
  listed in store/root.compose.edn (created, or added to in place, its other text kept); .gitignore gains store/**/*.lock, the stores' write locks. Each speaks usages/<kind>.edn inside the project:
  a project with no usages/ gets a copy of the pinned simple-made-automated's whole folder first, so a
  committed store never names a path outside its repository.
  Pre (else throws, naming each, writing nothing): every kind is a valid name, has no store yet, and has a usage.
  All or nothing: a failure after the first write removes what this call wrote. Returns the paths it created."
  ([top] (init! top kinds))
  ([top kinds]
   (let [own-usages? (fs/directory? (io/file top "usages"))]
     (when-let [why (seq (refusals top kinds own-usages?))]
       (throw (ex-info (str "init refused, nothing written: " (str/join "; " why)) {:refusals (vec why)})))
     (let [created (atom [])
           root    (root-path top)
           old     (when (fs/exists? root) (slurp root))
           ignore  (io/file top ".gitignore")
           old-ignore (when (fs/exists? ignore) (slurp ignore))]
       (try
         (when-not own-usages?
           (fs/copy-tree (session/pinned-usages) (io/file top "usages"))
           (swap! created conj (str (io/file top "usages"))))
         (doseq [d [(io/file top "store") (io/file top "store" "rdf")] :when (not (fs/exists? d))]
           (fs/create-dirs d)
           (swap! created conj (str d)))
         (doseq [k kinds :let [p (store-path top k)]]
           (swap! created conj (str p ".lock"))
           (rs/init! p (str (io/file top "usages" (str k ".edn"))) session/recorder)
           (swap! created conj p (str (fs/path (fs/parent p) (str k ".state.edn")))))
         (let [listed (vec (:compose (some-> old edn/read-string)))
               paths  (into listed (remove (set listed)) (for [k kinds] (str "rdf/" k ".edn")))]
           (spit root (compose-text old paths))
           (when-not old (swap! created conj root))
           (rs/check! root))
         (when-not (some #{lock-ignore} (some-> old-ignore str/split-lines))
           (spit ignore (str old-ignore (when (and old-ignore (not (str/ends-with? old-ignore "\n"))) "\n") lock-ignore "\n")))
         @created
         (catch Exception e
           (doseq [p (distinct (reverse @created)) :when (fs/exists? p)]
             (if (fs/directory? p) (fs/delete-tree p) (fs/delete p)))
           (when old (spit root old))
           (if old-ignore (spit ignore old-ignore) (fs/delete-if-exists ignore))
           (throw e)))))))

(defn- rating-usage
  "The project's usages/rating.edn, which simple-made-automated's checks read from the top: init puts it there."
  [top]
  (let [f (io/file top cc/rating-usage)]
    (when-not (fs/exists? f)
      (throw (ex-info (str "No " f ": run ai-behaviors-rdf init in " top " first") {:top top})))
    (str f)))

(defn unconfirmed
  "simple-made-automated's bb unconfirmed, from any project: what an LLM stated that no person confirmed, in the
  store or composition at `path` (default: the project's store/root.compose.edn), essential LLM ratings first.
  Rating axes come from the project's usages/rating.edn, else the pinned one, so a session store reads before init."
  [top path]
  (let [path (or path (root-path top))]
    (uc/unconfirmed (rs/reifiers path) (cc/rating-axes (session/usage-path top "rating")) (uc/asserting path))))

(defn untracked-stores
  "What git doesn't track yet under the project's store/, as paths from `top`, split as bb check splits what it
  tracks: :roots, each root.compose.edn; :lone, each store log (an .edn that is neither a snapshot nor a
  composition) with no root.compose.edn on disk in its directory or above, tracked or not. A store under a root
  is checked with that root, so a broken one is reported once, under its root. Ignored files aren't listed."
  [top]
  (let [files (->> (str/split (:out (shell {:dir top :out :string} "git" "ls-files" "-z" "--others" "--exclude-standard" "--" "store"))
                              #"\u0000")
                   (remove str/blank?)
                   (filter #(str/ends-with? % ".edn")))]
    {:roots  (vec (filter #(= "root.compose.edn" (fs/file-name %)) files))
     :lone   (vec (for [f files
                        :when (not (or (str/ends-with? f ".compose.edn") (str/ends-with? f ".state.edn")))
                        :when (not-any? #(fs/exists? (io/file top % "root.compose.edn"))
                                        (take-while some? (iterate #(some-> % fs/parent str) (some-> f fs/parent str))))]
                    f))}))

(defn- store-failure
  "rdf-star check!'s refusal of the store or composition at `path` (from `top`) as a {:check :store ...}, or nil."
  [top path]
  (try (rs/check! (str (io/file top path))) nil
       (catch clojure.lang.ExceptionInfo e {:check :store :path path :message (ex-message e) :data (ex-data e)})))

(defn check
  "simple-made-automated's bb check on the project whose git top is `top`, untracked stores included: bb check
  reads only what git tracks (it serves a pre-commit hook), while #=curate checks right after init and promote,
  before anything is staged. Its checks on the stores, on misplaced ratings and on :claims tags run, over the tracked
  roots and lone stores plus the untracked ones under store/ (`untracked-stores`): each check!ed, the roots' ratings checked for misplacement, and
  :claims tags resolved against every one's names. Its checks on tests accepted for claims don't run here, and a tag
  needs no acceptance: this tool records none. Uses convention-check's private parts at the pinned commit.
  Prints each failure to stderr; returns their count.
  Pre: the process runs inside `top` (the tracked part reads the current directory's working tree),
  and the project has usages/rating.edn (init's copy, or its own)."
  [top]
  (rating-usage top)
  (let [{:keys [top roots lone failures]} (#'cc/store-checks)
        from-top  #(str (io/file top %))
        untracked (untracked-stores top)
        failures  (into failures (keep #(store-failure top %)) (concat (:roots untracked) (:lone untracked)))
        all-roots (concat roots (:roots untracked))
        axes      (cc/rating-axes (from-top cc/rating-usage))
        failures  (cond-> (into failures
                                (mapcat #(#'cc/misplaced-ratings (claims/reifiers (from-top %)) axes))
                                (remove (set (map :path failures)) all-roots))
                    (empty? failures)
                    (into (#'cc/unresolved-claims (revision/readings top)
                                                  (#'cc/defined-names (map from-top (concat all-roots lone (:lone untracked))))
                                                  (constantly true))))]
    (binding [*out* *err*]
      (doseq [f failures] (prn f)))
    (count failures)))
