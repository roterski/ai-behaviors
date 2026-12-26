(ns ai-behaviors.rdf.session
  "A session's stores: ai/html-channel/<session>/rdf/<kind>.edn, one per kind of claim, each speaking the usage
  of that kind: the project's usages/<kind>.edn, else that of the simple-made-automated commit rdf/deps.edn pins.

  The stores are a build, never edited in place: every write (record-page, record-llm, and #=curate's confirm and
  record on a session store) adds one input to the session's input log (see `inputs`), rebuilds every store
  from that log and html-channel's answers into empty copies, and swaps them in only once each is recorded and
  checked; one that can't be built changes nothing. So a page answered again and recorded again leaves its final
  answers only, its earlier ones in the logs. A person's acts on one proposal answered on several pages resolve
  by time: the latest stands, and the others are recorded withdrawn or superseded (draft/restatement).
  The input log holds the record of what was said; the stores, its current state.
  `promote!`, and `confirm!` and `record-entries!` on any other store, write the store they're given (#=curate)."
  (:require [ai-behaviors.rdf.draft :as draft]
            [ai-behaviors.rdf.inputs :as inputs]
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

(defn pinned-usages
  "simple-made-automated's usages/ at the commit rdf/deps.edn pins: the classpath entry
  .../simple-made-automated/<commit>/usages (or .../simple-made-automated/usages under a :local/root),
  so no same-named file elsewhere on the classpath is taken for it. Nil when the dependency is absent."
  []
  (some #(when (re-find #"[/\\]simple-made-automated[/\\](?:[0-9a-f]{40}[/\\])?usages[/\\]?$" %) %)
        (str/split (or (System/getProperty "babashka.classpath") (System/getProperty "java.class.path") "")
                   (re-pattern (java.util.regex.Pattern/quote java.io.File/pathSeparator)))))

(defn usage-path
  "The usage of `kind` for a store of the project at `root`: its own usages/<kind>.edn, else the pinned
  simple-made-automated's. Throws, naming both places, when neither has one."
  [root kind]
  (let [own    (io/file root "usages" (str kind ".edn"))
        pinned (some-> (pinned-usages) (io/file (str kind ".edn")))]
    (cond (fs/exists? own)                  (str own)
          (and pinned (fs/exists? pinned))  (str pinned)
          :else (throw (ex-info (str "No usage for " kind ": neither " own " nor the pinned simple-made-automated's "
                                     (if pinned (str pinned) "usages/ (the dependency is not on the classpath)")
                                     " exists")
                                {:kind kind :root root})))))

(defn session-id [session-dir] (fs/file-name (fs/absolutize session-dir)))
(defn store-path [session-dir kind] (str (io/file session-dir "rdf" (str kind ".edn"))))
(defn draft-path [session-dir page] (str (io/file session-dir "rdf" (str page ".draft.edn"))))
(defn additions-path [session-dir page] (str (io/file session-dir "rdf" (str page ".additions.edn"))))

(defn session-store
  "[session-dir kind] when `path` is a session's store, <root>/ai/html-channel/<s>/rdf/<kind>.edn; else nil."
  [path]
  (let [p   (fs/absolutize path)
        rdf (fs/parent p)
        dir (some-> rdf fs/parent)
        [_ kind] (re-find #"^([^.]+)\.edn$" (str (fs/file-name p)))]
    (when (and kind dir (= "rdf" (str (fs/file-name rdf)))
               (try (project-root dir) true (catch clojure.lang.ExceptionInfo _ false)))
      [(str dir) kind])))

(defn- sidecar-files
  "{rev path} of `page`'s <page>@<rev>.claims.edn in `dir`, up to revision `upto` (every one when nil)."
  [dir page upto]
  (into {} (for [f (fs/glob dir (str page "@*.claims.edn"))
                 :let [rev (some-> (re-find #"@(\d+)\.claims\.edn$" (str f)) second parse-long)]
                 :when (and rev (or (nil? upto) (<= rev upto)))]
             [rev (str f)])))

(defn sidecars
  "{rev sidecar} of `page`'s <page>@<rev>.claims.edn in `session-dir`, up to revision `upto` if given:
  a draft reads those of the revisions up to the one the reader clicked Done on, not one the LLM wrote since."
  ([session-dir page] (sidecars session-dir page nil))
  ([session-dir page upto]
   (update-vals (sidecar-files session-dir page upto) #(edn/read-string (slurp %)))))

(defn- spit-edn [path x]
  (io/make-parents path)
  (spit path (with-out-str (pprint x))))

(defn- existing-names [path]
  (if (fs/exists? path) (set (rs/q path '[:find [?n ...] :where [_ :name ?n]])) #{}))

(defn- stores-context
  "What `draft` reads from the stores `path-of` ({kind → path}) names: those the proposals of `scs`
  ({rev sidecar}) name, and bugs, where findings record bugs and close them.
  {:proposed {name reifier} :known {kind #{names}}
  :asserting #{names of reifiers asserting their triple themselves}
  :affecting {bug {asserted :bug/affects reifier's name, who stated it}} :fix-of {bug #{its :bug/fix}}};
  a store not yet there has none."
  [path-of scs]
  (let [kinds     (distinct (cons "bugs" (for [[_ sc] scs [id p] (:proposals sc)] (draft/proposal-store id p))))
        paths     (into {} (for [k kinds :let [path (path-of k)] :when (fs/exists? path)] [k path]))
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

(defn- refuse-names! [writes existing new-names? updates]
  (when-let [ps (seq (name-problems writes existing new-names? updates))]
    (throw (ex-info (str "Names would merge: " (pr-str (vec ps))) {:problems (vec ps)}))))

(defn- refuse-review! [writes existing model]
  (when-let [ps (seq (mapcat (fn [[path es]] (review-problems (existing path) model es)) writes))]
    (throw (ex-info (str "Review can't write: " (pr-str (vec ps))) {:problems (vec ps)}))))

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
  "Records each store's entries of `writes` ({store-path [entries]}) as one entry, and check!s it:
  the project's stores (promote!, and #=curate's confirm and record outside a session).
  All or nothing: one store is written in one record!, which writes nothing when it refuses;
  several are staged in copies beside them (.staging.edn: a store's usage path is relative to it),
  and the copies replace the stores only once every one is recorded and checked.
  Every write holds its stores' directories locked from its name check to its last move, so two writers
  never stage from the same copy; a staged copy a killed run left is cleared first.
  `:review` {:model m} marks review's writes, which may name recorded entries and are held to `review-problems`;
  every other write refuses names already in their store.
  Pre (else throws, writing nothing): every store exists, and none is a session's (those are built: see the ns doc).
  Throws, writing nothing, on a name written twice, an existing name outside review (see `name-problems`),
  or a review entry `review-problems` refuses. Returns the store paths written."
  [writes {:keys [review]}]
  (let [writes (into (sorted-map) (filter (comp seq val)) writes)]
    (doseq [path (keys writes)]
      (when (session-store path)
        (throw (ex-info (str path " is a session's store, built from its input log: write it with record-page, record-llm, "
                             "confirm or record") {:path path})))
      (when-not (fs/exists? path)
        (throw (ex-info (str "No store at " path) {:path path}))))
    (with-dirs-locked (map #(str (fs/parent (fs/absolutize %))) (keys writes))
      (fn []
        (let [existing (into {} (for [path (keys writes)] [path (existing-names path)]))]
          (refuse-names! writes existing (not review) #{})
          (when review (refuse-review! writes existing (:model review))))
        (if (= 1 (count writes))
          (let [[path es] (first writes)]
            (rs/record! path (vec es) recorder)
            (rs/check! path))
          (let [staged (into {} (for [[path _] writes] [path (staging-path path)]))
                clear! #(doseq [[_ tmp] staged f (staged-files tmp)] (fs/delete-if-exists f))]
            (clear!)
            (try
              (doseq [[path es] writes :let [tmp (staged path)]]
                (fs/copy path tmp {:replace-existing true})
                (rs/record! tmp (vec es) recorder)
                (rs/check! tmp))
              (doseq [[path tmp] staged]
                (move! (state-path tmp) (state-path path))
                (move! tmp path))
              (finally (clear!)))))))
    (vec (keys writes))))

;; ---------------------------------------------------------------- the build

(defn- staged-path
  "Store `kind`'s path in a build tagged `tag`: <kind>.<tag>.edn beside the live store, whose usage path is
  relative to it; the live store's with no tag."
  [session-dir kind tag]
  (str (io/file session-dir "rdf" (str kind (when tag (str "." tag)) ".edn"))))

(defn- kinds-in
  "The kinds of the stores tagged `tag` (nil: the live ones) in the session's rdf/: those with a snapshot,
  <kind>[.<tag>].state.edn, which every recorded store has; drafts, additions and the LLM's files have none."
  [session-dir tag]
  (let [re (re-pattern (str "^([^.]+)" (when tag (str "\\." tag)) "\\.state\\.edn$"))]
    (sort (keep #(second (re-find re (str (fs/file-name %))))
                (when (fs/exists? (io/file session-dir "rdf")) (fs/list-dir (io/file session-dir "rdf")))))))

(defn- clear-staged! [session-dir tag]
  (doseq [f (fs/glob (io/file session-dir "rdf") (str "*." tag "{.edn,.state.edn,.edn.lock}"))]
    (fs/delete-if-exists f)))

(def ^:private kind-name
  "What a store kind may be: rdf/<kind>[.<tag>].edn and .state.edn are parsed by it (kinds-in)."
  #"[a-z0-9_-]+")

(defn- record-into!
  "Records `writes` ({kind [entries]}) into the stores `path-of` names, inside a build: no lock and no staging,
  since the build is staged whole. Refuses, writing none, names `writes` repeats or the stores already have
  (but `updates`), or, with `review` {:model m}, review's rule instead (`review-problems`).
  Creates a store not yet there from its kind's usage. Returns the kinds written.
  Throws, writing none, on a kind that isn't `kind-name`."
  [session-dir path-of writes {:keys [updates review]}]
  (when-let [bad (seq (remove #(re-matches kind-name (name %)) (keys writes)))]
    (throw (ex-info (str "Store kind " (pr-str (first bad)) " isn't [a-z0-9_-]+: "
                         "a store's files are named <kind>.<tag>.edn, so its kind can't hold a dot or other characters")
                    {:kinds (vec bad)})))
  (let [writes   (into (sorted-map) (filter (comp seq val)) writes)
        by-path  (into {} (for [[k es] writes] [(path-of k) es]))
        existing (into {} (for [path (keys by-path)] [path (existing-names path)]))]
    (refuse-names! by-path existing (not review) (set updates))
    (when review (refuse-review! by-path existing (:model review)))
    (doseq [[k es] writes :let [path (path-of k)]]
      (when-not (fs/exists? path)
        (rs/init! path (usage-path (project-root session-dir) k) recorder))
      (rs/record! path (vec es) recorder))
    (vec (keys writes))))

(defn- by-kind
  "{:entities {kind [...]} :claims {kind [...]}} as {kind [entities…, claims…]}: a kind's claims reference its entities."
  [{:keys [entities claims]}]
  (merge-with into (update-vals (or entities {}) vec) claims))

(defn- done-rev
  "The revision the reader clicked Done on, in `answers` (inputs/page-state's \"decisions\")."
  [answers] (get-in answers ["status" "rev"]))

(defn- page-draft
  "`page`'s draft against the stores `path-of` names, from its answers as of the Done at `done-at`
  and `scs` ({rev sidecar}), else its sidecars in the session up to that Done's revision.
  Throws when there's no sidecar, or the answers log no such Done."
  [session-dir path-of page done-at scs {:keys [by model]}]
  (let [{answers "decisions" conditions "conditions"} (inputs/page-state session-dir page done-at)
        scs     (or scs (sidecars session-dir page (done-rev answers)))]
    (when (empty? scs)
      (throw (ex-info (str "No " page "@<rev>.claims.edn in " session-dir " up to revision " (done-rev answers)
                           ": #rdf writes one with each revision") {:page page})))
    (draft/draft (merge {:session (session-id session-dir) :page page :answers answers :conditions conditions
                         :sidecars scs :by by :model model}
                        (stores-context path-of scs)))))

(defn- refuse-additions! [what d adds prefix model]
  (when-let [ps (seq (draft/additions-problems d adds prefix model))]
    (throw (ex-info (str what " can't be recorded: " (pr-str (vec ps))) {:problems (vec ps)}))))

(defn- confirmation-entry
  "`by`'s confirmation of the claim or rating `claim-name` in the store at `path`, given in chat at `at` and
  reported by `model` (see `confirm!`). Throws when there's no such reifier, no model, no person,
  a confidence other than low, medium or high, or a rating with none (its usage requires one)."
  [path claim-name {:keys [by model basis confidence at]}]
  (let [c (or (when (fs/exists? path) (first (filter #(= claim-name (:name %)) (rs/reifiers path))))
              (throw (ex-info (str "No claim " claim-name " in " path) {:claim claim-name})))]
    (when-not (draft/named? model)
      (throw (ex-info "A confirmation in chat names the model that reports it" {:claim claim-name})))
    (when (and (draft/rating? (second (:triple c))) (nil? confidence))
      (throw (ex-info (str claim-name " is a rating: its confirmation needs a confidence") {:claim claim-name})))
    (when (and confidence (not (some #{confidence} draft/confidences)))
      (throw (ex-info (str "Confidence " (pr-str confidence) " isn't one of " (str/join ", " (map name draft/confidences)))
                      {:confidence confidence})))
    (draft/confirmation c {:by by :at at :basis basis :confidence confidence
                           :evidence [(str "Confirmed in chat, reported by " model)]})))

(defn- read-entries
  "The entries a `record` input's file holds. Throws when it isn't a vector of entries."
  [file]
  (let [entries (edn/read-string (slurp file))]
    (when-not (vector? entries)
      (throw (ex-info (str "record takes a vector of entries, [entry …]; " file " holds "
                           (if (map? entries) "a map (record-llm's shape?)" (pr-str (type entries))))
                      {:file file})))
    entries))

(defn- inst [s] (java.util.Date/from (java.time.Instant/parse s)))

(defn- kept-sidecars
  "{rev sidecar} a record-page input kept with it (:sidecars, names in rdf/inputs/), the sidecars it was recorded with;
  nil when it kept none."
  [session-dir input]
  (not-empty (into {} (for [f (:sidecars input) :let [path (str (io/file session-dir "rdf" "inputs" f))]]
                        [(parse-long (second (re-find #"@(\d+)\.claims\.edn$" f))) (edn/read-string (slurp path))]))))

(defn- build-input!
  "Records `input` into the stores `path-of` names. Returns what its command returns: a page's or the LLM's kinds,
  a confirmation's name, a record's kinds."
  [session-dir path-of {:keys [cmd page by model done-at kind] :as input}]
  (let [kept #(inputs/kept-path session-dir input)]
    (case cmd
      "record-page" (let [d    (page-draft session-dir path-of page done-at (kept-sidecars session-dir input) {:by by :model model})
                          adds (when (:file input) (edn/read-string (slurp (kept))))]
                      (refuse-additions! "The additions" d adds (draft/prefix (session-id session-dir) page) model)
                      (record-into! session-dir path-of (by-kind {:entities (merge-with into (:entities d) (:entities adds))
                                                                  :claims   (merge-with into (:claims d) (:claims adds))})
                                    {:updates (:updates d)}))
      "record-llm"  (let [adds (edn/read-string (slurp (kept)))]
                      (refuse-additions! "The claims" {} adds (draft/prefix (session-id session-dir) "llm") model)
                      (record-into! session-dir path-of (by-kind adds) {}))
      "confirm"     (let [e (confirmation-entry (path-of kind) (edn/read-string (:claim input))
                                                {:by by :model model :basis (:basis input)
                                                 :at (inst (or (:said-at input) (:at input)))
                                                 :confidence (some-> (:confidence input) keyword)})]
                      (record-into! session-dir path-of {kind [e]} {})
                      (:name e))
      "record"      (record-into! session-dir path-of {kind (read-entries (kept))} {:review {:model model}})
      "withdraw"    nil
      (throw (ex-info (str "Unknown command " (pr-str cmd) " in " (inputs/log-path session-dir)) {:input input})))))

(defn- describe [{:keys [n cmd page file claim]}]
  (str cmd " " (or page file claim) " (input " n ")"))

(defn- refuse-other-person!
  "Throws when a page's record-pages in `log` name more than one person: a build states a page's answers
  by one person, so another person's answers would restate the first's as theirs. They answer on a new page."
  [log]
  (doseq [[page rs] (group-by :page (filter #(= "record-page" (:cmd %)) log))
          :let [[first-r & more] rs]
          other (take 1 (remove #(= (:by first-r) (:by %)) more))]
    (throw (ex-info (str (describe other) ": " page " was recorded by " (:by first-r) ", not " (:by other)
                         ": a page has one answerer, so " (:by other) " answers on a new page")
                    {:page page :by (:by first-r) :input other}))))

(defn- steps
  "The order a build replays `log` in: each page at its first record-page, carrying its latest one
  (its latest answers and additions); every other input where it is, but one a withdraw names, and withdraws.
  Throws when a page's record-pages name different people (refuse-other-person!)."
  [log]
  (refuse-other-person! log)
  (let [latest    (into {} (for [i log :when (= "record-page" (:cmd i))] [(:page i) i]))
        withdrawn (into #{} (for [i log :when (= "withdraw" (:cmd i))] (:input i)))]
    (second (reduce (fn [[seen out] i]
                      (cond (or (= "withdraw" (:cmd i)) (withdrawn (:n i))) [seen out]
                            (not= "record-page" (:cmd i)) [seen (conj out i)]
                            (seen (:page i))              [seen out]
                            :else                         [(conj seen (:page i)) (conj out (latest (:page i)))]))
                    [#{} []] log))))

(defn- build!
  "Builds the stores of `steps` (inputs, in order) into empty copies tagged `tag`, and check!s each.
  Returns {input's n → what it returned}. Throws, naming the input, when one can't be recorded or a store
  doesn't check; the copies stay for the caller to swap in or clear."
  [session-dir steps tag]
  (clear-staged! session-dir tag)
  (let [path-of #(staged-path session-dir % tag)
        results (reduce (fn [m i]
                          (assoc m (:n i)
                                 (try (build-input! session-dir path-of i)
                                      (catch clojure.lang.ExceptionInfo e
                                        (throw (ex-info (str (describe i) ": " (ex-message e)
                                                             (when (#{"confirm" "record"} (:cmd i))
                                                               (str " (`ai-behaviors-rdf withdraw " session-dir " " (:n i)
                                                                    "` takes it back)")))
                                                        (assoc (ex-data e) :input i) e))))))
                        {} steps)]
    (doseq [k (kinds-in session-dir tag)] (rs/check! (path-of k)))
    results))

(defn- swap-in!
  "Replaces the live stores with the build tagged `tag`: its stores moved in, snapshots first;
  a live store the build has none of removed (nothing in the log records into it any more)."
  [session-dir tag]
  (let [built (kinds-in session-dir tag)]
    (doseq [k built :let [from (staged-path session-dir k tag) to (store-path session-dir k)]]
      (move! (state-path from) (state-path to))
      (move! from to))
    (doseq [k (kinds-in session-dir nil) :when (not (some #{k} built)) :let [p (store-path session-dir k)]]
      (doseq [f [p (state-path p) (str p ".lock")]] (fs/delete-if-exists f)))))

(defn- refuse-unlogged!
  "Throws when the session has stores but no input log: they were written in place, before stores were built,
  and a build would drop whatever they hold."
  [session-dir]
  (when (and (seq (kinds-in session-dir nil)) (not (fs/exists? (inputs/log-path session-dir))))
    (throw (ex-info (str session-dir " has stores but no " (inputs/log-path session-dir)
                         ": they predate built stores. Move its rdf/ aside to record in it again")
                    {:dir session-dir}))))

(defn- with-session-locked [session-dir f]
  (let [rdf (io/file session-dir "rdf")]
    (fs/create-dirs rdf)
    (with-dirs-locked [(str rdf)] f)))

(defn- now [] (str (java.time.Instant/now)))

(defn- write-input!
  "Every write to a session's stores: logs `input` (`file`, if any, kept with it as :file, and `sidecar-paths`
  as :sidecars), and rebuilds the stores with it.
  Under the session's lock: keeps `file`, builds the log with `input` added into copies, swaps them in,
  then appends `input`. Returns what `input`'s command returned.
  Throws, changing nothing (log, kept files, stores), when the build refuses any input, naming it;
  or when the session has stores but no log (`refuse-unlogged!`)."
  [session-dir input file & [sidecar-paths]]
  (with-session-locked session-dir
    (fn []
      (refuse-unlogged! session-dir)
      (let [log   (inputs/read-log session-dir)
            n     (inc (count log))
            input (cond-> (assoc input :n n :at (now))
                    file               (assoc :file (inputs/keep-file! session-dir n file))
                    (seq sidecar-paths) (assoc :sidecars (mapv #(inputs/keep-file! session-dir n %) sidecar-paths)))]
        (try
          (let [results (build! session-dir (steps (conj log input)) "build")]
            (swap-in! session-dir "build")
            (inputs/append! session-dir input)
            (get results n))
          (catch Exception e
            (doseq [f (cons (:file input) (:sidecars input)) :when f]
              (fs/delete-if-exists (inputs/kept-path session-dir {:file f})))
            (throw e))
          (finally (clear-staged! session-dir "build")))))))

(defn rebuild!
  "Rebuilds the session's stores from its logs, adding no input: after a usage changed, say.
  Returns the kinds built. Throws, changing nothing, as `write-input!` does."
  [session-dir]
  (with-session-locked session-dir
    (fn []
      (refuse-unlogged! session-dir)
      (try (build! session-dir (steps (inputs/read-log session-dir)) "build")
           (swap-in! session-dir "build")
           (vec (kinds-in session-dir nil))
           (finally (clear-staged! session-dir "build"))))))

;; ---------------------------------------------------------------- commands

(defn write-draft!
  "Drafts `page`'s answers, as of the reader's last Done, as the next build will, and writes the draft file,
  with who answers (`by`) and that Done, for record-page. Returns the draft.
  A page not yet recorded is drafted against the live stores, which are the whole log's build; one recorded
  before, against a build of what precedes it, where it stays (see `steps`).
  Throws when the reader hasn't clicked Done (#html: no acting before Done), the page has no sidecar,
  another person recorded it (refuse-other-person!: record-page would refuse it), or the session has stores but no input log."
  [session-dir page {:keys [by model]}]
  (with-session-locked session-dir
    (fn []
      (refuse-unlogged! session-dir)
      (let [done-at (or (inputs/last-done session-dir page)
                        (throw (ex-info (str page " isn't done: its answers are drafted only after the reader clicks Done")
                                        {:page page})))
            log     (inputs/read-log session-dir)
            _       (refuse-other-person! (conj log {:cmd "record-page" :page page :by by :n (inc (count log))}))
            first?  (not-any? #(and (= "record-page" (:cmd %)) (= page (:page %))) log)
            d       (if first?
                      (page-draft session-dir #(store-path session-dir %) page done-at nil {:by by :model model})
                      (try (build! session-dir (vec (take-while #(not= page (:page %)) (steps log))) "probe")
                           (page-draft session-dir #(staged-path session-dir % "probe") page done-at nil {:by by :model model})
                           (finally (clear-staged! session-dir "probe"))))]
        (spit-edn (draft-path session-dir page) (assoc d :by by :done-at done-at))
        d))))

(defn record-page!
  "Records `page` as its draft file names it (who answered, the model, the Done it drafted), with the LLM's
  additions if <page>.additions.edn exists: the additions are kept with the input and the file removed,
  so a page recorded again has the additions written for it then, and none from before.
  The page's sidecars up to the Done's revision are kept with it too: builds read those, not a revision written since.
  Returns the kinds the page writes. Throws, changing nothing, when the draft names no model or person,
  or the build refuses (additions that don't only add: draft/additions-problems; names that would merge; …)."
  [session-dir page]
  (let [path  (draft-path session-dir page)
        d     (when (fs/exists? path) (edn/read-string (slurp path)))
        afile (additions-path session-dir page)]
    (when-not (and (:model d) (:by d) (:done-at d))
      (throw (ex-info (str path (if d " names no model, person or Done" " doesn't exist")
                           ": run draft, then record-page")
                      {:page page})))
    (let [rev   (done-rev (get (inputs/page-state session-dir page (:done-at d)) "decisions"))
          kinds (write-input! session-dir {:cmd "record-page" :page page :by (:by d) :model (:model d) :done-at (:done-at d)}
                              (when (fs/exists? afile) afile)
                              (vals (sort (sidecar-files session-dir page rev))))]
      (fs/delete-if-exists afile)
      kinds)))

(defn record-llm!
  "Records the LLM's own claims, such as #proceed's choices, from the EDN file at `path`
  ({:entities {kind [...]} :claims {kind [...]}}). Every claim must be `model`'s, and every name under <s>.llm,
  so none can take a page's names. Returns the kinds written."
  [session-dir path model]
  (write-input! session-dir {:cmd "record-llm" :model model} path))

(defn withdraw!
  "Takes back #=curate's input `n` (a confirm or record on a session store): logs a withdraw, so builds skip it,
  and rebuilds. The log keeps both. Returns the kinds built.
  Throws, changing nothing, when input `n` isn't a logged confirm or record, it's withdrawn already,
  or the build without it refuses."
  [session-dir n]
  (let [log (inputs/read-log session-dir)
        i   (some #(when (= n (:n %)) %) log)]
    (when-not (#{"confirm" "record"} (:cmd i))
      (throw (ex-info (str "Input " n (if i (str " is " (:cmd i)) " isn't in the log")
                           ": withdraw takes back a confirm or record (answer a page again instead)")
                      {:input n})))
    (when (some #(and (= "withdraw" (:cmd %)) (= n (:input %))) log)
      (throw (ex-info (str "Input " n " is withdrawn already") {:input n})))
    (write-input! session-dir {:cmd "withdraw" :input n} nil)
    (vec (kinds-in session-dir nil))))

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
  `confidence` (:low, :medium, :high) is its :rating/confidence. `said-at`, an ISO instant, is when the person
  said it (a backfilled chat message's time), its :claim/at; else now. Returns the confirmation's name.
  On a session's store it's an input of the session's log, built with the rest (see the ns doc).
  Throws, writing nothing, when there's no such reifier, no model, no person, a confidence other than low, medium
  or high, a rating with none (its usage requires one), or a `said-at` that isn't an ISO instant or is in the future."
  [path claim-name {:keys [by model basis confidence said-at]}]
  (when said-at
    (let [t (try (java.time.Instant/parse said-at)
                 (catch Exception _ (throw (ex-info (str "--at " said-at ": not an ISO instant, e.g. 2026-12-12T14:35:00Z")
                                                    {:at said-at}))))]
      (when (.isAfter t (java.time.Instant/now))
        (throw (ex-info (str "--at " said-at ": in the future") {:at said-at})))))
  (if-let [[dir kind] (session-store path)]
    (write-input! dir (cond-> {:cmd "confirm" :kind kind :claim (pr-str claim-name) :by by :model model :basis basis
                               :confidence (some-> confidence name)}
                        said-at (assoc :said-at said-at))
                  nil)
    (let [e (confirmation-entry path claim-name {:by by :model model :basis basis :confidence confidence
                                                 :at (if said-at (inst said-at) (java.util.Date.))})]
      (write-stores! {path [e]} {})
      (:name e))))

(defn record-entries!
  "Records the entries in the EDN file at `file` into the store at `path`, as the user directs in review
  (ratings, un-assertions, derived claims as `model`'s), then check!s it. Returns `path`.
  On a session's store it's an input of the session's log, built with the rest (see the ns doc).
  Throws, writing nothing, when the file isn't a vector of entries, or on what `review-problems` refuses;
  the store's usage refuses what doesn't fit."
  [path file model]
  (if-let [[dir kind] (session-store path)]
    (write-input! dir {:cmd "record" :kind kind :model model} file)
    (write-stores! {path (read-entries file)} {:review {:model model}}))
  path)
