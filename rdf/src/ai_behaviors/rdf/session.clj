(ns ai-behaviors.rdf.session
  "A session's stores: ai/html-channel/<session>/rdf/<kind>.edn, one per kind of claim, each speaking the usage
  of that kind: the project's usages/<kind>.edn, else $SMA_HOME/usages/<kind>.edn, a simple-made-automated checkout.
  Page and LLM records write only the session's own directory; `promote!`, `confirm!` and `record-entries!`
  write the store they are given (#=curate).
  Session stores are written only through this namespace: its staged writes hold <dir>/writes.lock,
  which rdf-star-store's own record! doesn't take, so a direct record! during one would be lost.
  Every write is followed by rdf-star's check! of the store written (R-checked is the project's; this is the session's)."
  (:require [ai-behaviors.rdf.draft :as draft]
            [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]
            [rdf-star :as rs]))

(def recorder "Who records, as :tx/by: the tool, on behalf of whoever stated each claim." "ai-behaviors-rdf")

(defn project-root
  "The project a session directory belongs to: it sits at <root>/ai/html-channel/<session>.
  Throws when `session-dir` isn't laid out so: the caller passed something else."
  [session-dir]
  (let [d (fs/absolutize session-dir)
        [hc ai root] [(fs/parent d) (some-> d fs/parent fs/parent) (some-> d fs/parent fs/parent fs/parent)]]
    (when-not (and root (= "html-channel" (str (fs/file-name hc))) (= "ai" (str (fs/file-name ai))))
      (throw (ex-info (str "Not a session directory, <root>/ai/html-channel/<session>: " session-dir) {:dir (str session-dir)})))
    (str root)))

(defn usage-path
  "The usage of `kind` for a store of the project at `root`: its own usages/<kind>.edn, else $SMA_HOME's.
  Throws, naming both places, when neither has one."
  [root kind]
  (let [own  (io/file root "usages" (str kind ".edn"))
        home (some-> (System/getenv "SMA_HOME") (io/file "usages" (str kind ".edn")))]
    (cond (fs/exists? own)                 (str own)
          (and home (fs/exists? home))     (str home)
          :else (throw (ex-info (str "No usage for " kind ": neither " own " nor $SMA_HOME/usages/" kind ".edn"
                                     (if home " exists" " (SMA_HOME is unset)"))
                                {:kind kind :root root})))))

(defn session-id [session-dir] (fs/file-name (fs/absolutize session-dir)))
(defn store-path [session-dir kind] (str (io/file session-dir "rdf" (str kind ".edn"))))
(defn draft-path [session-dir page] (str (io/file session-dir "rdf" (str page ".draft.edn"))))
(defn additions-path [session-dir page] (str (io/file session-dir "rdf" (str page ".additions.edn"))))

(defn sidecars
  "{rev sidecar} of every <page>@<rev>.claims.edn in `session-dir`."
  [session-dir page]
  (into {} (for [f (fs/glob session-dir (str page "@*.claims.edn"))
                 :let [rev (parse-long (second (re-find #"@(\d+)\.claims\.edn$" (str f))))]
                 :when rev]
             [rev (edn/read-string (slurp (fs/file f)))])))

(defn- spit-edn [path x]
  (io/make-parents path)
  (spit path (with-out-str (pprint x))))

(defn- existing-names [path]
  (if (fs/exists? path) (set (rs/q path '[:find [?n ...] :where [_ :name ?n]])) #{}))

(defn- stores-context
  "What `draft` reads from the session's stores: those the proposals of `scs` ({rev sidecar}) name, and bugs,
  where findings record bugs and close them. {:proposed {name reifier} :known {kind #{names}}
  :asserting #{names of reifiers asserting their triple themselves}
  :affecting {bug {asserted :bug/affects reifier's name, who stated it}} :fix-of {bug #{its :bug/fix}}};
  a store not yet there has none."
  [session-dir scs]
  (let [kinds     (distinct (cons "bugs" (for [[_ sc] scs [id p] (:proposals sc)] (draft/proposal-store id p))))
        paths     (into {} (for [k kinds :let [path (store-path session-dir k)] :when (fs/exists? path)] [k path]))
        reifiers  (into {} (for [[k path] paths] [k (rs/reifiers path)]))
        asserting (into #{} (for [[_ path] paths
                                  n (rs/q path '[:find [?n ...] :where [?r :rdf/asserted true] [?r :name ?n]])]
                              n))]
    {:proposed  (into {} (for [[_ rs'] reifiers r rs'] [(:name r) r]))
     :known     (into {} (for [[k path] paths] [k (existing-names path)]))
     :asserting asserting
     :affecting (reduce (fn [m [bug n by]] (assoc-in m [bug n] by)) {}
                        (for [r (get reifiers "bugs")
                              :let [[bug p] (:triple r)]
                              :when (and (= :bug/affects p) (asserting (:name r)))]
                          [bug (:name r) (get-in r [:annotations :claim/by])]))
     :fix-of    (if-let [path (get paths "bugs")]
                  (reduce (fn [m [bug f]] (update m bug (fnil conj #{}) f)) {}
                          (rs/q path '[:find ?n ?f :where [?b :bug/fix ?f] [?b :name ?n]]))
                  {})}))

(defn write-draft!
  "Drafts the entries for `page`'s answers and writes them to the page's draft file. Returns the draft.
  `state` is the page's state as html-channel gives it (get_decisions, wait): {\"done\" … \"decisions\" {…}}.
  Throws when the reader hasn't clicked Done (#html: no acting before Done), or the page has no sidecar."
  [session-dir page state {:keys [by model]}]
  (when-not (true? (get state "done"))
    (throw (ex-info (str page " isn't done: its answers are drafted only after the reader clicks Done") {:page page})))
  (let [scs (sidecars session-dir page)]
    (when (empty? scs)
      (throw (ex-info (str "No " page "@<rev>.claims.edn in " session-dir ": #rdf writes one with each revision") {:page page})))
    (let [d (draft/draft (merge {:session (session-id session-dir) :page page :answers (get state "decisions")
                                 :sidecars scs :by by :model model}
                                (stores-context session-dir scs)))]
      (spit-edn (draft-path session-dir page) d)
      d)))

(defn- name-problems
  "Names `writes` ({store-path entries}) would write twice, or, when `new-names?`, that their store already has
  (`existing`: {store-path names}) and `updates` doesn't list. The store would merge either silently, the later
  write winning (rdf-star-store: same name, same entity)."
  [writes existing new-names? updates]
  (let [named (for [[path es] writes e es :when (map? e) :let [n (:name e)] :when n] [path n])]
    (concat (for [[n k] (frequencies (map second named)) :when (> k 1)] {:name n :problem "written twice"})
            (when new-names?
              (for [[path n] named :when (and ((existing path) n) (not (contains? updates n)))]
                {:name n :problem (str "already in " path)})))))

(defn review-problems
  "Why review `entries` can't be written to a store that has the names `existing`, if any.
  Review changes what's recorded and adds what the user directs, but never states anything as a person:
  an entry may name a recorded entry (un-assert, re-rate, retract); a new reifier, claim or rating, must be
  the LLM's own (origin :llm, stated by `model`), which the user then confirms, on a page or by `confirm!`;
  a new entity may carry only a :description, since any other attribute would assert a triple with no reifier."
  [existing model entries]
  (vec (for [e entries
             :when (and (map? e) (:name e) (not (existing (:name e))))
             :let [p (cond
                       (:rdf/subject e)
                       (cond
                         (not (keyword? (:rdf/predicate e)))
                         "a reifier needs a keyword :rdf/predicate"
                         (not (draft/named? model))
                         "no model names the LLM, so review can add no claim or rating (R-llm-named)"
                         (not (and (= :llm (:claim/origin e)) (= model (:claim/by e))))
                         (str "a new claim or rating in review must be the LLM's own (:claim/origin :llm, :claim/by "
                              (pr-str model) "), for the user to confirm"))
                       (seq (dissoc e :name :description))
                       "a new entity in review may carry only :description")]
             :when p]
         {:name (:name e) :problem p})))

(defn- staging-path [path] (str/replace path #"\.edn$" ".staging.edn"))
(defn- state-path [path] (str/replace path #"\.edn$" ".state.edn"))
(defn- staged-files [tmp] [tmp (state-path tmp) (str tmp ".lock")])

(defn- move! [from to]
  (when (fs/exists? from) (fs/move from to {:replace-existing true})))

(defn- with-dirs-locked
  "Calls `f` holding each of `dirs` exclusively, in sorted order so two callers can't deadlock:
  a JVM lock for this process's threads, then a lock on <dir>/writes.lock for other processes,
  released when its channel closes (rdf-star-store's pattern; its own lock covers one record!, not a staged write)."
  [dirs f]
  (if-let [[dir & more] (seq (sort (distinct dirs)))]
    (let [lock (io/file dir "writes.lock")]
      (locking (.intern (str lock))
        (io/make-parents lock)
        (with-open [ch (java.nio.channels.FileChannel/open
                        (.toPath lock)
                        (into-array java.nio.file.StandardOpenOption
                                    [java.nio.file.StandardOpenOption/CREATE java.nio.file.StandardOpenOption/WRITE]))]
          (.lock ch)
          (with-dirs-locked more f))))
    (f)))

(defn write-stores!
  "Records each store's entries of `writes` ({store-path [entries]}) as one entry, and check!s it.
  All or nothing: one store is written in one record!, which writes nothing when it refuses;
  several are staged in copies beside them (.staging.edn: a store's usage path is relative to it),
  and the copies replace the stores only once every one is recorded and checked.
  Every write holds its stores' directories locked from its name check to its last move, so two writers
  never stage from the same copy; a staged copy a killed run left is cleared first.
  Options: `:usages` {store-path usage-path} creates a store not yet there;
  `:review` {:model m} marks review's writes, which may name recorded entries and are held to `review-problems`;
  every other write refuses names already in their store, but `:updates`, the names it restates on purpose
  (a page's re-rating: draft's :updates).
  Throws, writing nothing, on a name written twice, an existing name outside review (see `name-problems`),
  or a review entry `review-problems` refuses. Returns the store paths written."
  [writes {:keys [usages review updates]}]
  (let [writes (into (sorted-map) (filter (comp seq val)) writes)]
    (with-dirs-locked (map #(str (fs/parent (fs/absolutize %))) (keys writes))
      (fn []
        (let [existing (into {} (for [path (keys writes)] [path (existing-names path)]))]
          (when-let [ps (seq (name-problems writes existing (not review) (set updates)))]
            (throw (ex-info (str "Names would merge: " (pr-str (vec ps))) {:problems (vec ps)})))
          (when-let [ps (and review (seq (mapcat (fn [[path es]] (review-problems (existing path) (:model review) es))
                                                 writes)))]
            (throw (ex-info (str "Review can't write: " (pr-str (vec ps))) {:problems (vec ps)}))))
        (if (= 1 (count writes))
          (let [[path es] (first writes)]
            (when-not (fs/exists? path)
              (io/make-parents path)
              (rs/init! path (get usages path) recorder))
            (rs/record! path (vec es) recorder)
            (rs/check! path))
          (let [staged (into {} (for [[path _] writes] [path (staging-path path)]))
                clear! #(doseq [[_ tmp] staged f (staged-files tmp)] (fs/delete-if-exists f))]
            (clear!)
            (try
              (doseq [[path es] writes :let [tmp (staged path)]]
                (io/make-parents path)
                (if (fs/exists? path)
                  (fs/copy path tmp {:replace-existing true})
                  (rs/init! tmp (get usages path) recorder))
                (rs/record! tmp (vec es) recorder)
                (rs/check! tmp))
              (doseq [[path tmp] staged]
                (move! (state-path tmp) (state-path path))
                (move! tmp path))
              (finally (clear!)))))))
    (vec (keys writes))))

(defn- record-kinds!
  "Records `entities` and `claims` ({kind [...]}) into the session's stores, each kind's as one entry,
  creating a store from its kind's usage the first time (see `write-stores!`: all or nothing); `updates` are names
  it restates on purpose. Returns the kinds."
  [session-dir {:keys [entities claims]} & [updates]]
  (let [root  (project-root session-dir)
        kinds (sort (set (concat (keys entities) (keys claims))))
        path  #(store-path session-dir %)]
    (write-stores! (into {} (for [k kinds] [(path k) (concat (get entities k) (get claims k))]))
                   {:usages  (into {} (for [k kinds :when (not (fs/exists? (path k)))] [(path k) (usage-path root k)]))
                    :updates updates})
    kinds))

(defn- merge-entries [a b]
  {:entities (merge-with into (:entities a) (:entities b))
   :claims   (merge-with into (:claims a) (:claims b))})

(defn record-page!
  "Records `page`'s draft, and the LLM's additions to it if its additions file exists. Returns the kinds written.
  Pre: the draft exists (write-draft!); additions only add (draft/additions-problems), else throws, writing nothing."
  [session-dir page]
  (let [d     (edn/read-string (slurp (draft-path session-dir page)))
        afile (additions-path session-dir page)
        adds  (when (fs/exists? afile) (edn/read-string (slurp afile)))]
    (when-not (:model d)
      (throw (ex-info (str (draft-path session-dir page) " names no model, so the LLM's additions can't be checked: re-run draft")
                      {:page page})))
    (when-let [ps (seq (draft/additions-problems d adds (draft/prefix (session-id session-dir) page) (:model d)))]
      (throw (ex-info (str "The additions can't be recorded: " (pr-str (vec ps))) {:problems (vec ps)})))
    (record-kinds! session-dir (merge-entries d adds) (:updates d))))

(defn record-llm!
  "Records the LLM's own claims, such as #proceed's choices, from the EDN file at `path`
  ({:entities {kind [...]} :claims {kind [...]}}). Every claim must be `model`'s, and every name under <s>.llm,
  so none can take a page's names before its draft is recorded."
  [session-dir path model]
  (let [adds (edn/read-string (slurp path))]
    (when-let [ps (seq (draft/additions-problems {} adds (draft/prefix (session-id session-dir) "llm") model))]
      (throw (ex-info (str "The claims can't be recorded: " (pr-str (vec ps))) {:problems (vec ps)})))
    (record-kinds! session-dir adds)))

;; ---------------------------------------------------------------- promotion

(defn- ref? [x] (and (vector? x) (= 2 (count x)) (= :name (first x)) (keyword? (second x))))

(defn- rename-refs [renames x]
  (cond (ref? x)    [:name (get renames (second x) (second x))]
        (vector? x) (mapv #(rename-refs renames %) x)
        :else       x))

(def ^:private person-acts
  "The marks of a person's acts named after the reifier they answer (draft): <reifier><mark><who>."
  [".confirmed-by-" ".rejected-by-" ".rated-by-"])

(defn- with-persons-acts
  "`renames` plus, for each renamed reifier, the person's acts on it in `state-entities` (confirmations,
  rejections and their own ratings: `person-acts`), renamed after its plain name: what a person said follows it.
  An act `renames` names already keeps the user's name for it."
  [state-entities renames]
  (merge (into {}
               (for [{n :name} state-entities
                     [from to] renames
                     act person-acts
                     :let [mark (str (name from) act)]
                     :when (and (= (namespace n) (namespace from)) (str/starts-with? (name n) mark))]
                 [n (keyword (namespace to) (str (name to) act (subs (name n) (count mark))))]))
         renames))

(defn- with-bug-claims
  "`renames` plus, for each renamed bug, its :bug/affects reifiers in `state-entities`, renamed after it:
  <bug's plain name>.affects.<component's plain name, its namespace too: ns.name>; a promoted bug still says what it affects.
  An entry `renames` names already keeps the user's name for it.
  Throws, naming them, when a component those reifiers point at isn't renamed too: the project would lack it;
  or when two components' plain names give one reifier name (:a/b.c and :a.b/c both give a.b.c)."
  [state-entities renames]
  (let [claims  (for [r state-entities
                      :let [[_ bug] (:rdf/subject r)]
                      :when (and (= :bug/affects (:rdf/predicate r)) (contains? renames bug))]
                  r)
        lacking (sort (distinct (for [r claims :let [[_ c] (:rdf/object r)] :when (not (contains? renames c))] c)))]
    (when (seq lacking)
      (throw (ex-info (str "Promoting a bug needs the components it affects renamed too: " (pr-str (vec lacking)))
                      {:components (vec lacking)})))
    (let [named (for [r claims
                      :let [[_ bug] (:rdf/subject r) [_ c] (:rdf/object r) to (renames bug) k (renames c)]]
                  {:from (:name r) :component k
                   :to (keyword (namespace to) (str (name to) ".affects." (str (some-> (namespace k) (str ".")) (name k))))})]
      (doseq [[to xs] (group-by :to named) :let [cs (sort-by str (distinct (map :component xs)))] :when (next cs)]
        (throw (ex-info (str "Components " (str/join " and " cs) " give one claim name, " to ": rename one of them")
                        {:components (vec cs) :name to})))
      (merge (into {} (map (juxt :from :to)) named) renames))))

(defn promotion
  "The entries that copy `renames`' keys ({session-name plain-name}) out of `state-entities`
  (a session store's snapshot) under their plain names, with a bug's :bug/affects claims (`with-bug-claims`)
  and the person's acts on each (`with-persons-acts`):
  {:renames (all, acts included) :entities [...] :reifiers [...]}.
  References follow the renames. A reifier keeps who stated it, its origin and when, and gains
  its session name as evidence. A plain entity drops its predicates, and a reifier what other reifiers assert
  about it (a claim's ratings): they follow those reifiers' :rdf/asserted.
  Throws when a key of `renames` isn't in `state-entities`: the user named something the store hasn't."
  [state-entities renames]
  (let [known    (set (map :name state-entities))
        _        (when-let [missing (seq (remove known (keys renames)))]
                   (throw (ex-info (str "Not in the session store: " (pr-str (vec (sort missing)))) {:names (vec missing)})))
        renames  (with-persons-acts state-entities (with-bug-claims state-entities renames))
        picked   (filter (comp renames :name) state-entities)
        reifier? :rdf/subject
        plain    (for [e (remove reifier? picked)]
                   (into {:name (renames (:name e))}
                         (for [[k v] (dissoc e :name)
                               :when (not (and (vector? v) (seq v) (every? ref? v)))]
                           [k v])))
        asserted (set (for [r state-entities :when (reifier? r)] [(second (:rdf/subject r)) (:rdf/predicate r)]))
        reifiers (for [r (filter reifier? picked)]
                   (-> (into {} (for [[k v] r :when (not (asserted [(:name r) k]))] [k (rename-refs renames v)]))
                       (assoc :name (renames (:name r)))
                       (update :claim/evidence (fnil conj []) (str "Promoted from " (:name r)))))]
    {:renames renames :entities (vec plain) :reifiers (vec reifiers)}))

(defn rating-values-lacking
  "The rating values `reifiers` rate with (<axis>/<value>, a bare shared name: rating.edn) that neither `names`
  (the target store's) nor `entities` (written with them) define, as entities to write first: a rating
  references its value, and a store defines a value with its first rating on it."
  [reifiers entities names]
  (let [defined (into (set names) (map :name entities))]
    (vec (distinct (for [r reifiers
                         :let [p (:rdf/predicate r) o (:rdf/object r)]
                         :when (and (draft/rating? p) (ref? o) (= (namespace (second o)) (name p))
                                    (not (defined (second o))))]
                     {:name (second o)})))))

(defn promote!
  "Copies the claims and entities `renames` names from `session-store` into `project-store`, under plain names.
  The person's confirmations, rejections and ratings of each promoted reifier come along (see `promotion`),
  and the rating values they rate with that the project store lacks (`rating-values-lacking`).
  Throws, writing nothing, when a renames key isn't in the session store, a plain name is already in the project
  store, or two renames share one (write-stores!; P10: same names merge silently; a composition's record!
  refuses names its other stores define). Returns the plain names written, acts included."
  [session-store project-store renames]
  (rs/snapshot! session-store)
  (let [state                               (edn/read-string (slurp (state-path session-store)))
        {:keys [renames entities reifiers]} (promotion (:entities state) renames)
        values                              (rating-values-lacking reifiers entities (existing-names project-store))]
    (write-stores! {project-store (concat values entities reifiers)} {})
    (vec (vals renames))))

;; ---------------------------------------------------------------- review

(defn confirm!
  "Records `by`'s confirmation of the claim or rating named `claim-name` in the store at `path`, given in chat
  and reported by `model`, which its evidence says (a page's confirmation is the person's own click: see draft).
  `confidence` (:low, :medium, :high) is its :rating/confidence. Returns the confirmation's name.
  Throws, writing nothing, when there's no such reifier, no model, no person, a confidence other than low, medium
  or high, or a rating with none (its usage requires one)."
  [path claim-name {:keys [by model basis confidence]}]
  (let [c (or (first (filter #(= claim-name (:name %)) (rs/reifiers path)))
              (throw (ex-info (str "No claim " claim-name " in " path) {:claim claim-name})))]
    (when-not (draft/named? model)
      (throw (ex-info "A confirmation in chat names the model that reports it" {:claim claim-name})))
    (when (and (draft/rating? (second (:triple c))) (nil? confidence))
      (throw (ex-info (str claim-name " is a rating: its confirmation needs a confidence") {:claim claim-name})))
    (when (and confidence (not (some #{confidence} draft/confidences)))
      (throw (ex-info (str "Confidence " (pr-str confidence) " isn't one of " (str/join ", " (map name draft/confidences)))
                      {:confidence confidence})))
    (let [e (draft/confirmation c {:by by :at (java.util.Date.) :basis basis :confidence confidence
                                   :evidence [(str "Confirmed in chat, reported by " model)]})]
      (write-stores! {path [e]} {})
      (:name e))))

(defn record-entries!
  "Records the entries in the EDN file at `file` into the store at `path`, as the user directs in review
  (ratings, un-assertions, derived claims as `model`'s), then check!s it.
  Throws, writing nothing, when the file isn't a vector of entries, or on what `review-problems` refuses;
  the store's usage refuses what doesn't fit."
  [path file model]
  (let [entries (edn/read-string (slurp file))]
    (when-not (vector? entries)
      (throw (ex-info (str "record takes a vector of entries, [entry …]; " file " holds "
                           (if (map? entries) "a map (record-llm's shape?)" (pr-str (type entries))))
                      {:file file})))
    (write-stores! {path entries} {:review {:model model}}))
  path)
