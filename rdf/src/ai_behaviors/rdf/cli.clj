(ns ai-behaviors.rdf.cli
  "ai-behaviors-rdf: #rdf's tool. Run with no arguments for usage."
  (:require [babashka.pods :as pods]
            [babashka.process :refer [shell]]
            [clojure.edn :as edn]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]))

(def usage
  "Usage: ai-behaviors-rdf <command> …

  draft <session-dir> <page> --model NAME [--by NAME]
      Drafts the page's answers, as of the reader's last Done in <session-dir>/decisions.jsonl, into
      <session-dir>/rdf/<page>.draft.edn, from its <page>@<rev>.claims.edn sidecars. --by defaults to git's user.name.
      Prints what the draft leaves out: deferred, moot, ruled-out, answers for the LLM to add, unlisted answers,
      proposals' answers and bugs' closings already recorded, and others' claims a closed bug still has.
  sidecar <session-dir> <page>@<rev> --kind KIND [--leave-out VALUE,…]
      Writes <page>@<rev>.claims.edn from the saved revision <page>@<rev>.html, copying its questions and options
      (#=backfill: pages answered before #rdf was on). Refuses an existing sidecar, or a page with no data-question.
  record-page <session-dir> <page>
      Records the page as drafted, plus <session-dir>/rdf/<page>.additions.edn if it exists (kept with the input,
      then removed: a page recorded again takes the additions written for it then). Rebuilds the stores.
  record-llm <session-dir> <claims.edn> --model NAME
      Records the LLM's own claims, each stated by NAME ({:entities {kind [...]} :claims {kind [...]}}). Rebuilds the stores.
  withdraw <session-dir> <n>
      Takes back input n of the session's log, a confirm or record on a session store: builds skip it from then on.
  build <session-dir>
      Rebuilds the session's stores from its logs, adding nothing: after a usage changed, say.
  promote <session-store> <project-store> <renames.edn>
      Copies the names renames.edn maps ({session-name plain-name}) into the project store, under plain names.
  confirm <store> <claim-name> --by NAME --model MODEL [--confidence low|medium|high] [--basis TEXT] [--at INSTANT]
      Records NAME's confirmation, given in chat and reported by MODEL, of the claim or rating: a person's reifier
      on the same triple (R-confirm). A rating's confirmation needs --confidence. --at (ISO, not in the future) is
      when NAME said it, for a confirmation backfilled from a transcript; else now.
  record <store> <entries.edn> --model NAME
      Records the entries ([entry …]) the user directs in review, then check!s the store: changes to recorded
      entries, and new claims and ratings as NAME's own (origin :llm), for the user to confirm.

  init [<kind> …]
      In a project (run inside its git tree): creates store/rdf/<kind>.edn for each kind (default: decisions,
      assumptions, requirements, bugs) under store/root.compose.edn. A project with no usages/ first gets a copy
      of the pinned simple-made-automated's. Refuses, writing nothing, when a store exists or a kind has no usage.
  unconfirmed [<store-or-composition>]
      simple-made-automated's bb unconfirmed: the LLM's claims no person confirmed, essential LLM ratings first
      (default: the project's store/root.compose.edn).
  check
      simple-made-automated's bb check on the project, stores not yet staged included: each store against its usage, misplaced ratings,
      :claims tags. Exits 1 on any failure. Needs the project's usages/rating.edn (run init first).

  A session's stores are built from its logs, never edited: every write above to one, confirm and record included,
  is logged in <session-dir>/rdf/inputs.jsonl and rebuilds them all, or changes nothing.
  Usages: the project's usages/<kind>.edn, else the pinned simple-made-automated's.")

(defn- load-datahike!
  "rdf-star needs the Datahike pod; a dependency's pods aren't loaded for it, so load it unless bb.edn did."
  []
  (try (require 'datahike.pod)
       (catch Exception _ (pods/load-pod 'replikativ/datahike "0.8.1906"))))

(defn- opts [args]
  (let [[pos flags] (split-with #(not (str/starts-with? % "--")) args)]
    [(vec pos) (into {} (map (fn [[k v]] [(keyword (subs k 2)) v])) (partition 2 flags))]))

(defn- git-user []
  (let [{:keys [exit out]} (shell {:out :string :err :string :continue true} "git config user.name")]
    (when (zero? exit) (not-empty (str/trim out)))))

(defn- run [[cmd & args]]
  (let [[pos {:keys [by model basis confidence at kind leave-out]}] (opts args)
        s #(ns-resolve 'ai-behaviors.rdf.session %)
        p #(ns-resolve 'ai-behaviors.rdf.project %)
        top #((p 'git-top) ".")]
    (case cmd
      "draft"       (let [[dir page] pos
                          by (or by (git-user) (throw (ex-info "--by is needed: git has no user.name" {})))]
                      (when-not (and dir page model) (throw (ex-info usage {})))
                      (pprint (select-keys ((s 'write-draft!) dir page {:by by :model model})
                                           [:deferred :moot :ruled-out :for-llm :unlisted :already :still-affecting])))
      "sidecar"     (let [[dir page-rev] pos]
                      (when-not (and dir page-rev kind) (throw (ex-info usage {})))
                      (println ((ns-resolve 'ai-behaviors.rdf.sidecar 'write!) dir page-rev kind
                                (set (remove str/blank? (str/split (or leave-out "") #","))))))
      "record-page" (let [[dir page] pos] (pprint ((s 'record-page!) dir page)))
      "record-llm"  (let [[dir file] pos]
                      (when-not (and dir file model) (throw (ex-info usage {})))
                      (pprint ((s 'record-llm!) dir file model)))
      "build"       (let [[dir] pos] (pprint ((s 'rebuild!) dir)))
      "withdraw"    (let [[dir n] pos]
                      (when-not (and dir (some-> n parse-long)) (throw (ex-info usage {})))
                      (pprint ((s 'withdraw!) dir (parse-long n))))
      "promote"     (let [[from to file] pos] (pprint ((s 'promote!) from to (edn/read-string (slurp file)))))
      "confirm"     (let [[store claim] pos]
                      (when-not (and store claim by model) (throw (ex-info usage {})))
                      (pprint ((s 'confirm!) store (edn/read-string claim)
                               {:by by :model model :basis (or basis "Confirmed in review.")
                                :confidence (some-> confidence keyword) :said-at at})))
      "record"      (let [[store file] pos]
                      (when-not (and store file model) (throw (ex-info usage {})))
                      (pprint ((s 'record-entries!) store file model)))
      "init"        (doseq [path ((p 'init!) (top) (if (seq pos) pos @(p 'kinds)))] (println path))
      "unconfirmed" (pprint ((p 'unconfirmed) (top) (first pos)))
      "check"       (when (pos? ((p 'check) (top))) (System/exit 1))
      (throw (ex-info usage {})))))

(defn -main [& args]
  (when (empty? args) (println usage) (System/exit 0))
  (load-datahike!)
  (require 'ai-behaviors.rdf.session 'ai-behaviors.rdf.project 'ai-behaviors.rdf.sidecar)
  (try (run args)
       (catch clojure.lang.ExceptionInfo e
         (binding [*out* *err*] (println (ex-message e)))
         (System/exit 1))))
