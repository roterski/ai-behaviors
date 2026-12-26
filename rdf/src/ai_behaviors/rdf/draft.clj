(ns ai-behaviors.rdf.draft
  "From a decision page's answers and its claims sidecars, the store entries #rdf records: pure, no I/O.

  A sidecar, <page>@<rev>.claims.edn, is what the LLM knew when it wrote that revision of the page:
    {:page \"design\" :rev 3 :kind \"decisions\"               ; the page's default kind: a store name
     :questions {\"writer\" {:kind \"assumptions\"            ; optional, overrides the page's
                           :description \"Who writes …?\"
                           :options {\"hybrid\" {:description \"D. Hybrid\" :pick-if \"…\"}}}
                 \"f0\"    {:options {\"fix\" {}} :left-out [\"defer\"]}       ; backfill: an answer left out is deferred
                 \"f1\"    {:description \"The draft crashes on X\"         ; a finding: its bug, and options marking
                           :bug {:description \"…\" :symptom \"…\"         ; :bug :open or :bug :workaround
                                 :affects {\"draft\" \"draft.clj\"} :reproduced-on [\"a-test\"]}
                           :options {\"open\" {:description \"Leave open\" :bug :open}}}
                 \"f1-fixed\" {:fixes :s.p.bug/f1                       ; a recorded bug; an option :bug :fixed closes it
                              :options {\"fixed\" {:description \"Fixed: …\" :bug :fixed}}}
                 \"order\" {:ranked true :options {…}}               ; its picks are a ranking, first place first
                 \"sev\"   {:description \"How much does each matter?\"  ; a rating: each item its own question, sev.<item>,
                          :options {\"must\" {} \"skip\" {}}         ; answered with a value of the scale
                          :items {\"crash\" {:description \"Crash on empty input\"}}}}
     :proposals {\"p1\" {:store \"decisions\" :name :s.llm/x}}}   ; optional: the LLM's recorded claims and ratings

  Answers are html-channel's decisions, as get_decisions returns them under \"decisions\":
  {\"writer\" {\"value\" \"hybrid\" \"rev\" 3 \"at\" \"2026-12-11T…Z\"} \"writer-note\" {…} \"moot\" {…} …}.

  For each answered question, the chosen option becomes an asserted reifier on
  [question :claim/resolves option], stated by the person; every other option a quoted one on its own
  triple, stated by the LLM that wrote it, linked to the choice by :claim/alternativeTo.
  A question answered by a note or a free value alone has no option to resolve to: it is handed to the LLM.
  An answer that is a list (several picks) gives each pick such an asserted reifier. Of a :ranked question each pick's
  :claim/basis says its place, as the vocabulary has no attribute for one. An option not picked is linked to the first
  pick, as :claim/alternativeTo takes one claim, and its basis names all the picks: the link states no preference among them.
  A rating's item is a question like any other (`with-rating-items`), named <rating>-<item>.

  Each of the person's claims has the condition they had set when they gave that answer (`condition`).

  A proposal is a reifier the LLM recorded in the session's store of its kind before writing the page,
  answered by the person: a claim's \"confirm\" or \"reject\", or a rating's value (\"essentiality/essential\").
  The proposed value, or \"confirm\", is the person's confirmation on its triple (R-confirm); a rating's other value
  their own rating; \"reject\" their quoted reifier with :claim/rejected true.
  A rating answer carries its confidence; an impact rating's note is also its :rating/reason (rating.edn requires one).

  A bug (any known fault, simple-made-automated's CONVENTION) is recorded from a finding's option: :bug :open records
  the question in bugs with the bug entity and the person's [bug :bug/affects component] reifier per component;
  :bug :workaround the question in its own kind (a decision) and the bug with :bug/workaround the option's text;
  a :bug {:recorded <bug> :affects …} names a bug recorded on an earlier page, which these add to (and reopen,
  retracting its :bug/fix) instead of recording another.
  :bug :fixed, on a question naming a recorded bug with :fixes, the question in bugs and the person's
  affects reifiers on it un-asserted; :bug/fix the option's text once no one's asserted affects reifier is left,
  so a bug has a :bug/fix only while it affects nothing. Components are session-wide,
  <s>.component/<slug>, defined by the first bug on them in the bugs store."
  (:require [clojure.string :as str]))

(defn- blank?
  "Whether answer value `v` is no answer: nil, a blank string, or a list with no pick."
  [v] (or (nil? v) (and (string? v) (str/blank? v)) (and (sequential? v) (empty? v))))

(defn- answer [answers id] (get-in answers [id "value"]))

(defn named?
  "Whether `s` names someone: a non-blank string. A blank one names no one, person or model (R-llm-named)."
  [s] (and (string? s) (not (str/blank? s))))

(defn proposal-store
  "The kind of store proposal `id` of a sidecar names (`p`: {:store kind :name reifier}). Throws when it names none."
  [id p]
  (if-let [k (:store p)] (name k)
    (throw (ex-info (str "Proposal " id " names no :store: give the kind of store its reifier is in") {:proposal id}))))

(defn rating?
  "Whether predicate `p` is a rating axis: :rating/*."
  [p] (and (keyword? p) (= "rating" (namespace p))))

(defn slug
  "`v` as a name part: characters outside [A-Za-z0-9_-] become -. Not one-to-one: `draft` refuses IDs it merges."
  [v] (str/replace (str v) #"[^A-Za-z0-9_-]" "-"))

(defn names
  "Entity and reifier names for question `q` of `page` in session `s`; `v` an option's value.
  Questions and options share a namespace; reifiers have their own, so no reifier names an entity."
  [s page]
  (let [base (str s "." page)]
    {:question (fn [q] (keyword base (slug q)))
     :option   (fn [q v] (keyword base (str (slug q) "." (slug v))))
     :claim    (fn [q v] (keyword (str base ".claim") (str (slug q) "." (slug v))))
     :bug      (fn [q] (keyword (str base ".bug") (slug q)))
     :affects  (fn [q c] (keyword (str base ".claim") (str (slug q) ".affects." (slug c))))
     :component (fn [c] (keyword (str s ".component") (slug c)))}))

(defn prefix
  "The namespace every name #rdf writes for `page` of session `s` is, or sits under (see `under?`);
  with no page, the session's."
  ([s] (str s))
  ([s page] (str s "." page)))

(defn under?
  "Whether keyword `n`'s namespace is `prefix` or below it: `s.p` and `s.p.claim` are under `s.p`; `s.pq` isn't."
  [prefix n]
  (let [ns (str (namespace n))]
    (or (= ns prefix) (str/starts-with? ns (str prefix ".")))))

(defn- by-whom
  "Reifier `n`'s name with `mark` and who acted appended: <n><mark><who>, as two people's acts are two reifiers."
  [n mark who] (keyword (namespace n) (str (name n) mark (slug who))))

(defn- ref-or-literal [x] (if (keyword? x) [:name x] x))

(defn confirmation
  "A person's reifier asserting the triple of `claim` (as rdf-star/reifiers gives it: :name, :triple):
  R-confirm's confirmation, named <claim>.confirmed-by-<who>. `confidence`, when given, is its :rating/confidence,
  which a rating's usage requires; `evidence` where the confirmation was given."
  [claim {:keys [by at basis evidence confidence]}]
  (when-not (named? by)
    (throw (ex-info (str "A confirmation of " (:name claim) " names no one (:by " (pr-str by) ")") {:claim (:name claim)})))
  (let [[s p o] (:triple claim)]
    (cond-> {:name          (by-whom (:name claim) ".confirmed-by-" by)
             :rdf/subject   (ref-or-literal s) :rdf/predicate p :rdf/object (ref-or-literal o)
             :rdf/asserted  true
             :claim/by      by :claim/origin :person :claim/at at :claim/basis [basis]}
      evidence   (assoc :claim/evidence evidence)
      confidence (assoc :rating/confidence confidence))))

(defn- inst [s] (java.util.Date/from (java.time.Instant/parse s)))

(def confidences
  "The values :rating/confidence takes (rating.edn)."
  [:low :medium :high])

(def conditions
  "The values :claim/condition takes (claim.edn), positive to negative."
  [:focused :energized :ordinary :tired :rushed :distracted :other])

(defn- allowed!
  "`v`, answer `id`'s value, as one of `allowed` (keywords). Throws naming the answer and the allowed values
  when it's another: the store would refuse it with no word of which answer (page controls offer only these)."
  [id v allowed]
  (let [k (keyword v)]
    (when-not (some #{k} allowed)
      (throw (ex-info (str "Answer " id " is " (pr-str v) ", not one of " (str/join ", " (map name allowed)))
                      {:answer id :value v :allowed allowed})))
    k))

(defn- confidence
  "Question `q`'s own confidence, <q>-confidence, as one of `confidences`; nil when blank, or when <q>-confidence
  is itself a `listed` question. There is no page-wide one: confidence belongs to an answer. Throws on another value."
  [answers listed q]
  (let [id (str q "-confidence") v (answer answers id)]
    (when-not (or (listed id) (blank? v)) (allowed! id v confidences))))

(defn- question-confidence
  "The confidence of question `q` of sidecar `sc`: its own (`confidence`), else, for a rating's item, its rating's,
  <rating>-confidence: the kit gives items no confidence control, and one next to the scale is about these answers."
  [answers listed sc q]
  (or (confidence answers listed q)
      (when-let [r (get-in sc [:questions q :rating])] (confidence answers listed r))))

(defn- in-force
  "The line of `lines` (html-channel's log of one answer: [{\"value\" \"at\"}], in order) in force at instant `t`:
  the last one up to `t`; when there's none, or it's blank, the first one after `t` that isn't. nil when neither."
  [lines t]
  (let [after?  #(pos? (compare (inst (get % "at")) t))
        [before after] [(remove after? lines) (filter after? lines)]
        given?  #(not (blank? (get % "value")))]
    (or (when (some-> (last before) given?) (last before))
        (first (filter given? after)))))

(defn- condition
  "The condition annotations of an answer given at instant `t`: the condition set at that time, which the reader may
  change partway through a page; for an answer given before they set any, the first they set after it.
  :other comes with its text: the one in force before the condition next changes.
  `conditions` is the page's log of condition and condition-text (inputs/page-state); without one, `answers`' last.
  Throws when the condition isn't one of `conditions`' values (`allowed!`)."
  [{log :conditions :keys [answers]} t]
  (let [lines (group-by #(get % "id") (or log (for [id ["condition" "condition-text"] :when (get answers id)]
                                                (assoc (get answers id) "id" id))))
        line  (in-force (lines "condition") t)]
    (when line
      (let [c    (allowed! "condition" (get line "value") conditions)
            next-change (second (drop-while #(not (identical? line %)) (lines "condition")))
            text (when (= :other c)
                   (in-force (cond->> (lines "condition-text")
                               next-change (remove #(pos? (compare (inst (get % "at")) (inst (get next-change "at"))))))
                             t))]
        (cond-> {:claim/condition c}
          text (assoc :claim/condition-text (get text "value")))))))

(defn- question-entities
  "The question entity and its option entities, with their descriptions from sidecar `sc`."
  [{:keys [session page]} sc q]
  (let [{:keys [question option]} (names session page)
        {:keys [options description]} (get-in sc [:questions q])]
    (into [(cond-> {:name (question q)} description (assoc :description description))]
          (for [[o {d :description}] (sort-by key options)]
            (cond-> {:name (option q o)} d (assoc :description d))))))

(defn- bug-mark
  "The :bug mark of option `v` of question `q`: :open, :workaround, :fixed, or nil."
  [sc q v] (some-> (get-in sc [:questions q :options v :bug]) keyword))

(defn- kind-of
  "The store kind question `q` of sidecar `sc` is recorded in: bugs when the picked option `v` leaves a bug open or
  closes one, else the question's :kind, else the page's. A question's entities and claims go to one store,
  since its claims reference its entities."
  ([sc q] (kind-of sc q nil))
  ([sc q v]
   (name (or (when (#{:open :fixed} (bug-mark sc q v)) "bugs") (get-in sc [:questions q :kind]) (:kind sc)
             (throw (ex-info (str "Question " q " has no :kind, and its sidecar no default") {:question q}))))))

(defn- bug-entries
  "What option `v` of question `q` records about a bug, by its :bug mark (see the namespace doc), into bugs:
  {:entities [...] :claims [...] :updates [names the bugs store already has]}; nil for an option with no mark.
  `stated` are the person's annotations of the answer (by, origin, at, evidence, confidence, condition).
  Pre (else throws): the bug the question's :fixes or its :bug's :recorded names is one the session's bugs store has (`known`).
  `affecting` is {bug {name of an asserted :bug/affects reifier, who stated it}} of that store, `fix-of` {bug #{its :bug/fix}}.
  :open and :workaround on a :recorded bug add to it, and retract its :bug/fix: it affects something again.
  :fixed withdraws only the person's own affects claims; others' are in :still-affecting [{:bug :claim :by}],
  and while any is left :bug/fix isn't set (the option's text stays in the answered question).
  With none of theirs left it returns {:already [bug]}: the person closed it before, and nothing is written.
  Post: a bug has a :bug/fix only while no asserted affects reifier is on it."
  [{:keys [session page known affecting fix-of]} sc q v note stated]
  (let [{:keys [bug affects component]} (names session page)
        {b :bug fixes :fixes options :options} (get-in sc [:questions q])
        text  (get-in options [v :description] v)
        mark  (bug-mark sc q v)
        basis (fn [what] [(if (blank? note) (str what " on page " page ".") note)])
        recorded! (fn [n what]
                    (when-not (contains? (get known "bugs" #{}) n)
                      (throw (ex-info (str "Question " q " " what " " (pr-str n) ", which the session's bugs store hasn't")
                                      {:question q :bug n}))))]
    (case mark
      nil nil
      (:open :workaround)
      (let [recorded (:recorded b)
            n        (or recorded (bug q))
            _        (when recorded (recorded! n "names the recorded bug"))]
        {:entities (into (if recorded
                           (cond-> [] (= :workaround mark) (conj {:name n :bug/workaround [text]}))
                           [(cond-> {:name n}
                              (:description b)    (assoc :description (:description b))
                              (:symptom b)        (assoc :bug/symptom (:symptom b))
                              (= :workaround mark) (assoc :bug/workaround [text]))])
                         (for [[c d] (sort-by key (:affects b))
                               :when (not (contains? (get known "bugs" #{}) (component c)))]
                           (cond-> {:name (component c)} d (assoc :description d))))
         :claims (vec (for [[c _] (sort-by key (:affects b))]
                        (cond-> (merge {:name          (affects q c)
                                        :rdf/subject   [:name n]
                                        :rdf/predicate :bug/affects
                                        :rdf/object    [:name (component c)]
                                        :rdf/asserted  true}
                                       stated
                                       {:claim/basis (basis (if (= :open mark) "Left open" "Worked around"))})
                          (seq (:reproduced-on b)) (assoc :observed/reproducedOn (vec (:reproduced-on b))))))
         :retractions (vec (for [f (sort (get fix-of n))] [:db/retract [:name n] :bug/fix f]))
         :updates (if recorded [n] [])})
      :fixed
      (do (recorded! fixes "closes")
          (let [by     (:claim/by stated)
                claims (sort-by key (get affecting fixes))
                own    (vec (for [[r who] claims :when (= by who)] r))
                others (vec (for [[r who] claims :when (not= by who)] {:bug fixes :claim r :by who}))]
            (if (empty? own)
              {:already [fixes] :still-affecting others}
              {:entities (if (seq others) [] [{:name fixes :bug/fix text}])
               :claims   (mapv (fn [r] {:name r :rdf/asserted false}) own)
               :updates  (into [fixes] own)
               :still-affecting others}))))))

(defn- question-claims
  "Entities and claims for question `q`, answered with options `picks` and `note`, from sidecar `sc`, and what its
  option records about a bug (`bug-entries`) as :bug. `several?`: the answer is a list, so the picks are in the
  reader's order when the question is :ranked, else in the page's.
  Pre (else throws): an option with a :bug mark is the only pick, since it says what the finding comes to."
  [{:keys [session page answers by model listed] :as ctx} sc q picks several? note]
  (let [{:keys [question option claim]} (names session page)
        {:keys [options ranked]} (get-in sc [:questions q])
        _        (when-let [marked (and (next picks) (seq (filter #(bug-mark sc q %) picks)))]
                   (throw (ex-info (str "Question " q " is answered " (str/join ", " picks) ", but " (str/join ", " marked)
                                        " says what the bug comes to: answer it alone, or without it")
                                   {:question q :picks (vec picks)})))
        v        (first picks)
        ranked?  (and several? ranked)
        kind     (kind-of sc q v)
        {rev "rev" at "at"} (get answers q)
        at       (inst at)
        evidence [(str "html-channel " session "/" page "@" rev)]
        conf     (question-confidence answers listed sc q)
        basis    (fn [o fallback] (if-let [p (:pick-if (get options o))] [p] [fallback]))]
    {:kind     kind
     :bug      (bug-entries ctx sc q v note
                            (merge {:claim/by by :claim/origin :person :claim/at at :claim/evidence evidence}
                                   (when conf {:rating/confidence conf})
                                   (condition ctx at)))
     :entities (question-entities ctx sc q)
     :claims   (into (vec
                      (for [[i v] (map-indexed vector picks)]
                       (merge {:name          (claim q v)
                              :rdf/subject   [:name (question q)]
                              :rdf/predicate :claim/resolves
                              :rdf/object    [:name (option q v)]
                              :rdf/asserted  true
                              :claim/by      by
                              :claim/origin  :person
                              :claim/at      at
                              :claim/basis   (cond-> (if (blank? note) (basis v (str "Chosen on page " page ", revision " rev ".")) [note])
                                               ranked? (conj (str "Ranked " (inc i) " of " (count picks) " on page " page ", revision " rev ".")))
                              :claim/evidence evidence}
                             (when conf {:rating/confidence conf})
                             (condition ctx at))))
                     (for [o (sort (keys options)) :when (not-any? #{o} picks)]
                       {:name           (claim q o)
                        :rdf/subject    [:name (question q)]
                        :rdf/predicate  :claim/resolves
                        :rdf/object     [:name (option q o)]
                        :claim/by       model
                        :claim/origin   :llm
                        :claim/at       at
                        :claim/basis    (cond-> (basis o (str "Offered as an option on page " page "."))
                                          several? (conj (str (if ranked? "Not ranked; ranked: " "Not picked; picked: ") (str/join ", " picks) ".")))
                        :claim/evidence evidence
                        :claim/alternativeTo [:name (claim q v)]}))}))

(defn- in-force?
  "Whether the person's act `r` (as rdf-star/reifiers gives it) stands: it asserts its triple itself
  (its name in `asserting`), or it rejects it."
  [asserting r]
  (or (contains? asserting (:name r)) (true? (get-in r [:annotations :claim/rejected]))))

(defn- same-matter?
  "Whether reifier `x` is about what a proposal on triple [s p o] puts to the person:
  the same triple for a claim; the same subject and axis for a rating, whatever the value."
  [[s p o] x]
  (let [[xs xp xo] (:triple x)]
    (if (rating? p) (and (= s xs) (= p xp)) (= [s p o] [xs xp xo]))))

(defn- later?
  "Whether reifier `x` (as rdf-star/reifiers gives it) was stated after entry `act`: by :claim/at, strictly."
  [x act]
  (let [t (get-in x [:annotations :claim/at])]
    (boolean (and (inst? t) (inst? (:claim/at act)) (pos? (compare t (:claim/at act)))))))

(defn- superseded
  "`act` as an answer a later one of the person's overrides: stated, but no longer standing."
  [act]
  (if (true? (:claim/rejected act)) (assoc act :claim/rejected false) (assoc act :rdf/asserted false)))

(defn- restatement
  "The person's act `act` on a proposal's triple `t`, as a re-rating (rating.edn): the latest of their acts on the
  same matter stands. Their other standing acts in `proposed` stated before `act` are withdrawn in the same entry
  (un-asserted; a rejection un-rejected); when one stated after `act` stands (a page recorded again keeps its place
  in the build, so a later page may have answered since), `act` is recorded superseded, withdrawing nothing.
  Equal times: `act`, the later page, wins. An earlier record of `act` itself is restated under its name rather than duplicated.
  Each person's act keeps one name (.confirmed-by-, .rejected-by-, .rated-by-), so changing an answer toggles them.
  A restated act's basis replaces its earlier one: the earlier values it doesn't repeat are retracted
  in the same entry ([:db/retract …]; the store's log keeps them), as :claim/basis is a list that recording adds to.
  Returns {:claims [...] :updates [names the store already has] :already [name]}: :already when `act` stands
  and nothing else of theirs does, so nothing is written."
  [{:keys [proposed asserting by]} t act]
  (let [mine     (filter #(and (= :person (get-in % [:annotations :claim/origin]))
                               (= by (get-in % [:annotations :claim/by]))
                               (same-matter? t %))
                         (vals proposed))
        earlier  (some #(when (= (:name act) (:name %)) %) mine)
        others   (filter #(and (not= (:name act) (:name %)) (in-force? asserting %)) mine)
        newer?   (some #(later? % act) others)
        act      (if newer? (superseded act) act)
        withdraw (when-not newer?
                   (for [x others]
                     (if (true? (get-in x [:annotations :claim/rejected]))
                       {:name (:name x) :claim/rejected false}
                       {:name (:name x) :rdf/asserted false})))
        restate? (not (and earlier (in-force? asserting earlier) (not newer?)))
        stale    (when (and earlier restate?)
                   (for [b (get-in earlier [:annotations :claim/basis]) :when (not (some #{b} (:claim/basis act)))]
                     [:db/retract [:name (:name act)] :claim/basis b]))]
    {:claims  (cond-> (vec withdraw) restate? (into (concat stale [act])))
     :updates (vec (concat (map :name withdraw) (when (and earlier restate?) [(:name act)])))
     :already (if (or restate? (seq withdraw)) [] [(:name act)])}))

(defn- proposal-entries
  "Entities and claims for proposal `id`, answered `v` with `note`, from sidecar `sc`: see the namespace doc.
  Pre (else throws): the proposal is in `proposed` (its store's reifiers by name) and the LLM's;
  `v` is one it can take; a rating's answer has a confidence, and an impact rating's a note, its reason:
  rating.edn requires both.
  Post: {:kind :entities :claims :updates :already :matter :act}, the act re-rated against the person's earlier ones
  (`restatement`); :matter is what it answers (`same-matter?`), :act the name of the act that stands after it."
  [{:keys [session page answers by listed proposed known] :as ctx} sc id v note]
  (let [{n :name :as prop} (get-in sc [:proposals id])
        store  (proposal-store id prop)
        r      (or (get proposed n)
                   (throw (ex-info (str "Proposal " id " names " n ", which the session's " store " store hasn't") {:proposal id})))
        _      (when (not= :llm (get-in r [:annotations :claim/origin]))
                 (throw (ex-info (str "Proposal " id " names " n ", which isn't the LLM's: only its proposals are put to the person")
                                 {:proposal id})))
        [s p o] (:triple r)
        {rev "rev" at "at"} (get answers id)
        conf   (confidence answers listed id)
        page-of (str "page " page ", revision " rev)
        base   (merge {:claim/by by :claim/origin :person :claim/at (inst at)
                       :claim/evidence [(str "html-channel " session "/" page "@" rev)]}
                      (when conf {:rating/confidence conf})
                      (condition ctx (inst at)))
        basis  (fn [fallback] [(if (blank? note) fallback note)])
        need-confidence! #(when-not conf
                            (throw (ex-info (str "Proposal " id " rates, and its answer has no confidence: set " id "-confidence") {:proposal id})))
        reason (fn [] (when (= :rating/impact p)
                        (when (blank? note)
                          (throw (ex-info (str "Proposal " id " rates impact, and its answer has no reason: write it in " id "-note")
                                          {:proposal id})))
                        {:rating/reason note}))
        value  (when (and (rating? p) (string? v)) (keyword v))
        act    (fn [entities e] (merge {:kind store :entities entities
                                        :matter (if (rating? p) [store s p] [store s p o]) :act (:name e)}
                                       (restatement ctx [s p o] e)))]
    (cond
      (if (rating? p) (= value o) (= v "confirm"))
      (do (when (rating? p) (need-confidence!))
          (act [] (merge (confirmation r {:by by}) base {:claim/basis (basis (str "Confirmed on " page-of "."))} (reason))))

      (and (not (rating? p)) (= v "reject"))
      (act [] (merge {:name (by-whom n ".rejected-by-" by)
                      :rdf/subject (ref-or-literal s) :rdf/predicate p :rdf/object (ref-or-literal o)
                      :claim/rejected true :claim/basis (basis (str "Rejected on " page-of "."))}
                     base))

      (and value (= (namespace value) (name p)))
      (do (need-confidence!)
          (act (if (contains? (get known store #{}) value) [] [{:name value}])
               (merge {:name (by-whom n ".rated-by-" by)
                       :rdf/subject (ref-or-literal s) :rdf/predicate p :rdf/object [:name value]
                       :rdf/asserted true :claim/basis (basis (str "Rated on " page-of "."))}
                      base (reason))))

      :else
      (throw (ex-info (str "Proposal " id " was answered " (pr-str v) ", which it can't take: "
                           (if (rating? p) (str "a value of " (name p) ", as " (subs (str o) 1)) "\"confirm\" or \"reject\""))
                      {:proposal id :value v})))))

(def ^:private not-questions
  "Answer IDs that aren't questions: html-channel's reserved IDs and #html's page controls (its question rule)."
  #{"status" "notes" "sources" "hunks" "moot" "ask" "asks" "deeper" "condition" "condition-text"})

(defn- with-rating-items
  "Sidecar `sc` with each rating (a question with :items) replaced by its items, each a question of its own as
  html-channel saves them, ID.KEY: the rating's description then the item's, the scale's values as its options,
  the rating's kind and :left-out, and the rating's ID as :rating.
  Throws when :items isn't a non-empty map of item to {:description …}, when the rating has no :options (its scale),
  a :bug, :fixes or :ranked, which are about one finding or a list, or when an item's ID is also a question's."
  [sc]
  (let [qs     (:questions sc)
        items  (fn [[id {:keys [items options] :as q}]]
                 (let [refuse (fn [what] (throw (ex-info (str "Rating " id " " what) {:question id})))]
                   (when-not (and (map? items) (seq items) (every? string? (keys items)) (every? map? (vals items)))
                     (refuse (str "has :items " (pr-str items) ": give a map of each item to what it is, {\"<item>\" {:description \"…\"}}")))
                   (when (empty? options) (refuse "has no :options: give the values of its scale"))
                   (when-let [ks (seq (filter #(contains? q %) [:bug :fixes :ranked]))]
                     (refuse (str "has " (str/join ", " ks) ", which a rating can't take: ask that as a question of its own")))
                   (for [[k {d :description}] items :let [item (str id "." k)]]
                     (do (when (contains? qs item) (refuse (str "has item " k ", and " item " is also a question")))
                         [item (assoc (select-keys q [:kind :left-out :options])
                                      :rating id
                                      :description (str/join " " (remove blank? [(:description q) (or d k)])))]))))]
    (cond-> sc
      qs (assoc :questions (into {} (mapcat #(if (contains? (val %) :items) (items %) [%])) qs)))))

(defn- question-id?
  "Whether answer ID `id` can be a question: a `listed` one, or one that isn't reserved, a note or confidence
  of a question, or a diff hunk's answer (ID.KEY, with ID in `hunks`, html-channel's record of the page's hunks).
  Any other ID.KEY is a rating's item. A listed question wins over the suffixes: `release-note`."
  [listed hunks id]
  (or (contains? listed id)
      (not (or (not-questions id)
               (str/ends-with? id "-note")
               (str/ends-with? id "-confidence")
               (contains? hunks (first (str/split id #"\." 2)))))))

(defn- name-collisions
  "Question IDs, and option values of one question, that `slug` maps to one name: [{:question q :ids [...]}]."
  [sc]
  (let [clash (fn [ids] (->> ids (group-by slug) vals (filter next) (map sort)))]
    (concat (for [ids (clash (keys (:questions sc)))] {:ids (vec ids)})
            (for [[q {:keys [options]}] (sort-by key (:questions sc)) ids (clash (keys options))]
              {:question q :ids (vec ids)}))))

(defn- refuse-name-collisions!
  "Throws when, in any sidecar of `revs`, two question IDs, or two option values of one question, share a name,
  or an ID is both a question and a proposal."
  [sidecars revs]
  (doseq [rev (sort revs) :let [sc (get sidecars rev) cs (some-> sc name-collisions)]]
    (when (seq cs)
      (throw (ex-info (str "Revision " rev " has IDs that map to one name; rename them on the page: " (pr-str (vec cs)))
                      {:rev rev :collisions (vec cs)})))
    (when-let [both (seq (filter (set (keys (:questions sc))) (keys (:proposals sc))))]
      (throw (ex-info (str "Revision " rev " has IDs that are both a question and a proposal: " (pr-str (vec (sort both))))
                      {:rev rev :ids (vec both)})))))

(defn- bug-name?
  "Whether `n` is a bug's name: <s>.<page>.bug/<question>."
  [n] (and (keyword? n) (boolean (some-> (namespace n) (str/ends-with? ".bug")))))

(defn- refuse-bad-bugs!
  "Throws, naming the question, when a sidecar of `revs` marks an option with a :bug its question can't take:
  :open or :workaround on a question with no :bug, :fixed on one with no :fixes, a mark that's none of them;
  or gives a :bug whose :affects isn't a non-empty map of component to description (strings; what it affects
  is its claim, bugs.edn), with two components of one name, or whose :reproduced-on isn't a list of strings;
  a :bug whose :recorded isn't a bug's name, or that has both :recorded and the :description or :symptom it already has;
  or a :fixes that isn't a bug's name (<s>.<page>.bug/<question>)."
  [sidecars revs]
  (doseq [rev (sort revs)
          [q {b :bug fixes :fixes options :options}] (sort-by key (:questions (get sidecars rev)))]
    (when b
      (let [{as :affects ro :reproduced-on rec :recorded} b
            refuse (fn [what] (throw (ex-info (str "Question " q "'s :bug " what) {:question q})))]
        (when-not (and (map? as) (seq as) (every? string? (keys as)) (every? string? (vals as)))
          (refuse (str "has :affects " (pr-str as) ": give a map of each component it affects to what it is, {\"<slug>\" \"<description>\"}")))
        (when-let [same (seq (for [[_ cs] (group-by slug (keys as)) :when (next cs)] (vec (sort cs))))]
          (refuse (str "has :affects components that map to one name; rename them: " (pr-str (vec same)))))
        (when-not (or (nil? ro) (and (sequential? ro) (every? string? ro)))
          (refuse (str "has :reproduced-on " (pr-str ro) ": give a list of strings, [\"<failing test or place>\"]")))
        (when (some? rec)
          (when-not (bug-name? rec)
            (refuse (str "has :recorded " (pr-str rec) ", which isn't a bug's name, <s>.<page>.bug/<question>")))
          (when-let [ks (seq (filter #(contains? b %) [:description :symptom]))]
            (refuse (str "has :recorded and " (str/join ", " ks) ", which the recorded bug already has: drop them"))))))
    (when (and fixes (not (bug-name? fixes)))
      (throw (ex-info (str "Question " q "'s :fixes " (pr-str fixes) " isn't a bug's name, <s>.<page>.bug/<question>")
                      {:question q :fixes fixes})))
    (doseq [[v {m :bug}] (sort-by key options) :when m :let [m (keyword m)]]
      (when-let [why (cond (not (#{:open :workaround :fixed} m)) "isn't :open, :workaround or :fixed"
                           (and (#{:open :workaround} m) (not b)) "needs the question's :bug"
                           (and (= :fixed m) (not fixes)) "needs the question's :fixes, the bug it closes")]
        (throw (ex-info (str "Question " q "'s option " v " has :bug " (pr-str m) ", which " why) {:question q :option v}))))))

(defn- refuse-contrary-acts!
  "Throws when two of a page's proposals leave two acts of the person standing on one matter
  (one claim's triple, or one rating's subject and axis): rating.edn keeps one rating per rater and axis,
  and a confirmation and a rejection of one triple contradict. `acts` is [[proposal-id matter act-name]]."
  [acts]
  (doseq [[_ xs] (group-by second acts) :when (< 1 (count (distinct (map #(nth % 2) xs))))]
    (throw (ex-info (str "Proposals " (str/join " and " (sort (map first xs)))
                         " are answered so that two of your answers would stand on one matter: answer only one of them")
                    {:proposals (vec (sort (map first xs)))}))))

(defn- with-bug-entities
  "`drafted` (bug-store entities) with `entities` added: one of a name already drafted is merged into it,
  its :bug/workaround texts added to the drafted ones (two findings on one page can name one recorded bug),
  its other attributes the drafted entity's (a component is defined by the first finding naming it)."
  [drafted entities]
  (reduce (fn [es e]
            (if-let [i (first (keep-indexed (fn [i x] (when (= (:name e) (:name x)) i)) es))]
              (update es i (fn [x] (cond-> (merge e x)
                                     (or (:bug/workaround x) (:bug/workaround e))
                                     (assoc :bug/workaround (vec (distinct (concat (:bug/workaround x) (:bug/workaround e))))))))
              (conj es e)))
          (vec drafted) entities))

(defn- refuse-closing-and-adding!
  "Throws, naming the questions, when one page's answers both close a bug (:bug :fixed) and add to it
  (:bug :open or :workaround on a finding naming it :recorded): the bug would come out fixed and affecting something.
  `bug-acts` is [[question bug mark]]."
  [bug-acts]
  (doseq [[b xs] (group-by second bug-acts)
          :let [closing (sort (for [[q _ m] xs :when (= :fixed m)] q))
                adding  (sort (for [[q _ m] xs :when (not= :fixed m)] q))]
          :when (and (seq closing) (seq adding))]
    (throw (ex-info (str "Questions " (str/join ", " closing) " close bug " b " and " (str/join ", " adding)
                         " add to it, on one page: answer only one way")
                    {:bug b :closing (vec closing) :adding (vec adding)}))))

(defn draft
  "The entries for the page's answers, by store kind, and what they leave out:
  {:model m :entities {kind [...]} :claims {kind [...]}
   :deferred [q] :moot [q] :ruled-out [{:question :value}] :for-llm [{:question :rev :value :note}]
   :unlisted [{:question :value :note}] :already [name] :updates [name] :still-affecting [{:bug :claim :by}]}; a proposal left unanswered is in :deferred,
  one with only a note in :for-llm as {:proposal id :rev :note}, and a deferred question's note there too, as
  {:question q :rev :deferred <its left-out value> :note}: deferring records no answer, but the note may imply claims. A proposal's answer is re-rated against the person's
  earlier acts on it (`restatement`): an act that already stands is in :already, not drafted again; entries that
  restate or withdraw recorded ones are drafted under their recorded names, listed in :updates.
  A rating value two answers define is drafted once.
  `asserting` is the set of names in those stores that assert their triple themselves.
  `sidecars` is {rev sidecar}; the page's questions and proposals are its latest revision's.
  `proposed` is {name reifier} of the stores the proposals name, `known` {kind #{names}} their names.
  Pre: each answered question is in the sidecar of the revision it was answered on (else throws: the caller's sidecar is incomplete);
  in the latest revision and each revision an answer was given on, no two question IDs, nor two option values
  of one question, share a name (else throws: the page's IDs need renaming).
  Throws, too, when two proposals' answers would leave two of the person's acts standing on one matter,
  or when its answers both close a bug and add to it (`refuse-closing-and-adding!`).
  Post: one asserted person claim per option a question is answered with, in the store of the question's kind,
  or in bugs for an option marked :bug :open or :fixed; nothing for a bug the person already closed (in :already),
  nor for deferred (an answer with a value its sidecar's :left-out lists, a backfilled Defer, among them), moot or
  ruled-out questions (one ruled-out pick among several holds the whole answer back, its entry listing them as :picks);
  a list's values that aren't options of its question are in :for-llm, its other picks drafted;
  every answered question ID the latest sidecar doesn't list is in :unlisted, unrecorded."
  [{:keys [answers sidecars by] :as ctx}]
  (when-not (named? by)
    (throw (ex-info (str "The draft names no person (:by " (pr-str by) "): answers are stated by someone") {:by by})))
  (let [sidecars (update-vals sidecars with-rating-items)
        latest-rev (apply max (keys sidecars))
        revs    (into #{latest-rev} (keep #(get % "rev")) (vals answers))
        _       (refuse-name-collisions! sidecars revs)
        _       (refuse-bad-bugs! sidecars revs)
        latest  (get sidecars latest-rev)
        moot    (or (answer answers "moot") {})
        hunks   (or (answer answers "hunks") {})
        questions (set (keys (:questions latest)))
        proposals (set (keys (:proposals latest)))
        listed  (into questions proposals)
        ctx     (assoc ctx :listed listed)
        given   (fn [id] (not (blank? (answer answers id))))
        asked   (->> (keys answers)
                     (map #(if (listed %) % (str/replace % #"-note$" "")))
                     (filter #(question-id? listed hunks %))
                     distinct)
        unlisted (->> asked
                      (remove listed)
                      (filter #(or (given %) (given (str % "-note"))))
                      sort
                      (mapv #(cond-> {:question %}
                               (given %)              (assoc :value (answer answers %))
                               (given (str % "-note")) (assoc :note (answer answers (str % "-note"))))))]
    (as-> (reduce
     (fn [acc q]
       (let [v    (answer answers q)
             note (answer answers (str q "-note"))
             rev  (or (get-in answers [q "rev"]) (get-in answers [(str q "-note") "rev"]))
             sc   (when rev (get sidecars rev))
             several? (sequential? v)
             v    (if several? (vec (distinct v)) v)
             vs   (if several? v [v])
             ruled (filter #(and (string? %) (contains? moot (str q "=" %))) vs)
             option? #(and (string? %) (contains? (get-in sc [:questions q :options]) %))
             picks (filterv option? vs)
             others (vec (remove option? vs))]
         (cond
           (or (contains? moot q) (contains? moot (get-in latest [:questions q :rating])))
           (update acc :moot conj q)
           (and (blank? v) (blank? note))           (update acc :deferred conj q)
           (seq ruled)
           (update acc :ruled-out into (for [r ruled] (cond-> {:question q :value r} several? (assoc :picks vs))))
           (nil? sc)
           (throw (ex-info (str "No sidecar for revision " rev ", where " q " was answered") {:question q :rev rev}))
           (proposals q)
           (cond
             (not (contains? (:proposals sc) q))
             (throw (ex-info (str "The sidecar of revision " rev " lacks proposal " q) {:proposal q :rev rev}))
             (blank? v) (update acc :for-llm conj {:proposal q :rev rev :note note})
             :else (let [{:keys [kind entities claims updates already matter act]} (proposal-entries ctx sc q v note)
                         drafted (set (map :name (get-in acc [:entities kind])))]
                     (-> acc
                         (update :acts conj [q matter act])
                         (update-in [:entities kind] (fnil into []) (remove (comp drafted :name) entities))
                         (update-in [:claims kind] (fnil into []) claims)
                         (update :updates into updates)
                         (update :already into already))))
           (not (contains? (:questions sc) q))
           (throw (ex-info (str "The sidecar of revision " rev " lacks question " q) {:question q :rev rev}))
           (and (not (blank? v)) (every? (set (get-in sc [:questions q :left-out])) vs))
           (cond-> (update acc :deferred conj q)
             (not (blank? note)) (update :for-llm conj {:question q :rev rev :deferred v :note note}))
           (seq picks)
           (let [{:keys [kind entities claims bug]} (question-claims ctx sc q picks several? note)
                 b       (get-in sc [:questions q])
                 v       (first picks)
                 acc     (cond-> (update acc :still-affecting into (:still-affecting bug))
                           (seq others) (update :for-llm conj {:question q :rev rev :value others})
                           (bug-mark sc q v)
                           (update :bug-acts conj [q (or (:fixes b) (get-in b [:bug :recorded]) ((:bug (names (:session ctx) (:page ctx))) q))
                                                  (bug-mark sc q v)]))]
             (if (seq (:already bug))
               (update acc :already into (:already bug))
               (-> acc
                   (update-in [:entities kind] (fnil into []) entities)
                   (update-in [:claims kind] (fnil into []) claims)
                   (cond-> bug (-> (update-in [:entities "bugs"] with-bug-entities (:entities bug))
                                   (update-in [:claims "bugs"] (fnil into []) (concat (:retractions bug) (:claims bug)))
                                   (update :updates into (:updates bug)))))))
           ;; no option to resolve to: the LLM adds the claim, about the question and options drafted here
           :else (-> acc
                     (update-in [:entities (kind-of sc q v)] (fnil into []) (question-entities ctx sc q))
                     (update :for-llm conj (cond-> {:question q :rev rev}
                                             (not (blank? v)) (assoc :value v)
                                             (not (blank? note)) (assoc :note note)))))))
     {:model (:model ctx) :entities {} :claims {} :deferred [] :moot [] :ruled-out [] :for-llm [] :unlisted unlisted :already [] :updates [] :still-affecting []
      :acts [] :bug-acts []}
     (concat (sort questions) (sort proposals))) d
      (do (refuse-contrary-acts! (:acts d))
          (refuse-closing-and-adding! (:bug-acts d))
          (dissoc d :acts :bug-acts)))))

(defn additions-problems
  "Why the LLM's `additions` ({:entities {kind [...]} :claims {kind [...]}}) can't be recorded with `draft`, if any.
  The LLM only adds: every claim it adds is its own (origin :llm, stated by `model`, R-llm-named),
  each list holds only its own items (a claim has :rdf/subject, an entity hasn't: the store tells them by that),
  every name it writes is under `prefix`, but a rating's value, which every store shares (rating.edn: <axis>/<value>,
  defined by a store's first rating on it), as a bare entity a rating among the additions takes;
  and none names an entry of the draft, so it can't drop, replace or annotate what the person stated."
  [draft additions prefix model]
  (let [drafted (set (for [k [:entities :claims] [_ es] (get draft k) e es] (:name e)))
        items   (for [k [:entities :claims] [_ es] (get additions k) e es] [k e])
        values  (set (for [[_ c] items
                           :let [p (:rdf/predicate c) [ref v] (:rdf/object c)]
                           :when (and (rating? p) (= :name ref) (keyword? v) (= (namespace v) (name p)))]
                       v))
        value?  (fn [e] (and (= [:name] (keys e)) (values (:name e))))]
    (vec (concat
          (for [[k e] items :when (not= (= k :claims) (contains? e :rdf/subject))]
            {:name (:name e) :problem (if (= k :claims)
                                        "under :claims but not a claim (no :rdf/subject)"
                                        "a claim (it has :rdf/subject) under :entities")})
          (for [[k c] items :when (contains? c :rdf/subject)
                p [(when (not= :llm (:claim/origin c)) "a claim the LLM adds must have :claim/origin :llm")
                   (when-not (and (named? model) (= model (:claim/by c)))
                     (if (named? model)
                       (str "a claim the LLM adds must have :claim/by " (pr-str model))
                       "no model names the LLM, so it can add no claim (R-llm-named)"))]
                :when p]
            {:name (:name c) :problem p})
          (for [[_ e] items :when (not (or (under? prefix (:name e)) (value? e)))]
            {:name (:name e) :problem (str "names must be in " prefix " or under it")})
          (for [[_ e] items :when (drafted (:name e))]
            {:name (:name e) :problem "names an entry of the draft, which the LLM may not change"})))))
