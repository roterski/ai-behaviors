(ns ai-behaviors.rdf.sidecar-test
  "#=backfill's inputs: a sidecar built from a saved page revision, recorded like any page's; and a chat
  confirmation dated when it was said (confirm --at). Fixtures are made up: no project's pages are copied here."
  (:require [ai-behaviors.rdf.session :as session]
            [ai-behaviors.rdf.sidecar :as sidecar]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [rdf-star :as rs]))

(def ^:private page-html
  "<!DOCTYPE html><html><head><style>h2 { color: red }</style><script>var s = '<section data-question=\"x\">';</script></head>
<body><main>
<section data-question=\"condition\"><label><input type=\"radio\" data-decision=\"condition\" value=\"tired\"> Tired</label></section>
<!-- <section data-question=\"commented\"> -->
<section data-question=\"store\">
  <h2>1. Where the answers are kept</h2>
  <p>Context.</p>
  <label class=\"opt\"><input type=\"radio\" name=\"store\" data-decision=\"store\" value=\"sqlite\"><span><b>SQLite</b>: one file &amp; no server.
    <small>Pick if: one user. · If wrong: migrate (low). · <i>probable · LLM inference</i></small></span></label>
  <label class=\"opt\"><input type=\"radio\" name=\"store\" data-decision=\"store\" value=\"postgres\"><span>Postgres &#8212; a server</span></label>
  <label class=\"opt\"><input type=\"radio\" name=\"store\" data-decision=\"store\" value=\"defer\"><span>Defer: decide later.</span></label>
  <label><input type=\"radio\" data-decision=\"store-confidence\" value=\"high\"> high</label>
  <textarea data-decision=\"store-note\"></textarea>
</section>
<section data-question=\"go\"><h3>Ship it?</h3>
  <button data-decision=\"go\" data-choice=\"yes\">Yes, ship</button><button data-clear=\"go\">Clear</button></section>
<section data-question=\"lang\"><h3>Language</h3>
  <select data-decision=\"lang\"><option value=\"clj\">Clojure</option><option value=\"py\">Python</option></select></section>
<section data-question=\"promote-x\" class=\"np\"><label><input type=\"checkbox\" data-decision=\"promote-x\"> <b>x</b> · a minor thing</label></section>
<button data-decision=\"status\" data-choice=\"done\">Done</button>
</main></body></html>")

(deftest questions-are-copied-from-the-page
  (let [qs (sidecar/questions page-html)]
    (is (= #{"store" "go" "lang" "promote-x"} (set (keys qs)))
        "every data-question section but condition; nothing from comments or scripts")
    (is (= "1. Where the answers are kept" (get-in qs ["store" :description])))
    (is (= {"sqlite"   {:description "SQLite: one file & no server." :pick-if "one user."}
            "postgres" {:description "Postgres — a server"}
            "defer"    {:description "Defer: decide later."}}
           (get-in qs ["store" :options]))
        "label texts, entities decoded; the pick-if up to the next ·; confidence and note aren't options")
    (is (= {"yes" {:description "Yes, ship"}} (get-in qs ["go" :options])))
    (is (= {"clj" {:description "Clojure"} "py" {:description "Python"}} (get-in qs ["lang" :options])))
    (is (empty? (get-in qs ["promote-x" :options])) "a checkbox with no value is a question with no options")))

(deftest questions-read-html-channel-s-other-markup
  (testing "a container is any element bearing data-question, nested ones included"
    (is (= {"a" {:description "A?" :options {"x" {:description "X"}}}
            "b" {:description "B?" :options {"y" {:description "Y"}}}}
           (update-vals (sidecar/questions (str "<div data-question=\"a\"><h2>A?</h2><div><label><input type=\"radio\" data-decision=\"a\" value=\"x\"> X</label></div>"
                                                "<div data-question=\"b\"><h3>B?</h3><label><input type=\"radio\" data-decision=\"b\" value=\"y\"> Y</label></div></div>"))
                        #(dissoc % :first-label)))))
  (testing "unquoted attribute values"
    (is (= {"x" {:description "X"}}
           (get-in (sidecar/questions "<section data-question=a><h2>A?</h2><label><input type=radio data-decision=a value=x> X</label></section>") ["a" :options]))))
  (testing "every named character reference, numeric ones by code point"
    (is (= "A \u2014 B\u2026 \ud83d\ude00 &nosuch;"
           (get-in (sidecar/questions "<section data-question=\"a\"><h2>A &mdash; B&hellip; &#128512; &nosuch;</h2></section>") ["a" :description]))))
  (testing "a label named by for= gives its text to the input"
    (is (= {"x" {:description "The X option"}}
           (get-in (sidecar/questions "<section data-question=\"a\"><h2>A?</h2><input id=\"i1\" type=\"radio\" data-decision=\"a\" value=\"x\"><label for=\"i1\">The X option</label></section>") ["a" :options]))))
  (testing "a label starting with Pick if keeps its text as the description"
    (is (= {"x" {:description "Pick if you dare: the bold one"}}
           (get-in (sidecar/questions "<section data-question=\"a\"><h2>A?</h2><label><input type=\"radio\" data-decision=\"a\" value=\"x\"> Pick if you dare: the bold one</label></section>") ["a" :options]))))
  (testing "markup-like text in a textarea isn't a question"
    (is (= #{"a"} (set (keys (sidecar/questions "<section data-question=\"a\"><h2>A?</h2><textarea data-decision=\"a-note\">&lt;x&gt; <section data-question=\"zz\"></textarea></section>")))))))

(defn- with-session
  "Calls (f root dir) in a temp project with the pinned usages, session s."
  [f]
  (let [root (fs/file (fs/create-temp-dir {:prefix "rdf-sidecar"}))
        dir  (io/file root "ai" "html-channel" "s")]
    (try
      (fs/copy-tree (session/pinned-usages) (io/file root "usages"))
      (fs/create-dirs dir)
      (f (str root) (str dir))
      (finally (fs/delete-tree root)))))

(deftest write-builds-the-sidecar-once
  (with-session
    (fn [_ dir]
      (spit (io/file dir "p@2.html") page-html)
      (let [out (sidecar/write! dir "p@2" "decisions" #{"defer"})
            sc  (edn/read-string (slurp out))
            bytes (slurp out)]
        (is (= (str (io/file dir "p@2.claims.edn")) out))
        (is (= {:page "p" :rev 2 :kind "decisions"} (select-keys sc [:page :rev :kind])))
        (is (= #{"sqlite" "postgres"} (set (keys (get-in sc [:questions "store" :options])))) "defer left out")
        (is (= ["defer"] (get-in sc [:questions "store" :left-out])) "and listed, for draft to defer")
        (is (nil? (get-in sc [:questions "go" :left-out])) "only where the question had it")
        (testing "refuses, writing nothing"
          (is (thrown-with-msg? Exception #"never rewritten" (sidecar/write! dir "p@2" "decisions" #{})))
          (is (= bytes (slurp out)) "the existing sidecar is untouched")
          (spit (io/file dir "old@1.html") "<html><body><button data-choice=\"a\">A</button></body></html>")
          (is (thrown-with-msg? Exception #"no data-question" (sidecar/write! dir "old@1" "decisions" #{})))
          (is (not (fs/exists? (io/file dir "old@1.claims.edn"))))
          (is (thrown-with-msg? Exception #"No saved revision" (sidecar/write! dir "q@1" "decisions" #{})))
          (is (thrown-with-msg? Exception #"not <page>@<rev>" (sidecar/write! dir "p" "decisions" #{}))))
        (testing "pure: the same revision gives the same bytes"
          (fs/delete out)
          (sidecar/write! dir "p@2" "decisions" #{"defer"})
          (is (= bytes (slurp out))))))))

(deftest a-backfilled-page-records-like-any-page
  (with-session
    (fn [_ dir]
      (spit (io/file dir "p@1.html") page-html)
      (spit (io/file dir "decisions.jsonl")
            (str (json/generate-string {"page" "p" "rev" 1 "id" "store" "value" "sqlite" "at" "2026-12-12T10:00:00Z"}) "\n"
                 (json/generate-string {"page" "p" "rev" 1 "id" "status" "value" "done" "at" "2026-12-12T10:01:00Z"}) "\n"))
      (sidecar/write! dir "p@1" "decisions" #{"defer"})
      (session/write-draft! dir "p" {:by "Ann" :model "M"})
      (session/record-page! dir "p")
      (let [store (session/store-path dir "decisions")
            r (first (filter #(= :s.p.claim/store.sqlite (:name %)) (rs/reifiers store)))]
        (is (:asserted? r) "the reader's pick, recorded from the copied sidecar")
        (is (= "Ann" (get-in r [:annotations :claim/by])))
        (is (= :person (get-in r [:annotations :claim/origin])))))))

(deftest a-left-out-answer-is-deferred-not-recorded
  (with-session
    (fn [_ dir]
      (spit (io/file dir "t@1.html") page-html)
      (spit (io/file dir "decisions.jsonl")
            (str (json/generate-string {"page" "t" "rev" 1 "id" "store" "value" "defer" "at" "2026-12-12T10:00:00Z"}) "\n"
                 (json/generate-string {"page" "t" "rev" 1 "id" "status" "value" "done" "at" "2026-12-12T10:01:00Z"}) "\n"))
      (sidecar/write! dir "t@1" "decisions" #{"defer"})
      (let [d (session/write-draft! dir "t" {:by "Ann" :model "M"})]
        (is (some #{"store"} (:deferred d)) "as the kit's Defer: deferred")
        (is (empty? (:for-llm d)) "nothing for the LLM to record")
        (is (empty? (get-in d [:claims "decisions"])))))))

(def ^:private llm-choice
  {:entities {"decisions" [{:name :s.llm/db} {:name :s.llm/db.postgres}]}
   :claims   {"decisions" [{:name :s.llm.claim/db.postgres :rdf/subject [:name :s.llm/db] :rdf/predicate :claim/resolves
                            :rdf/object [:name :s.llm/db.postgres] :claim/by "M" :claim/origin :llm
                            :claim/at #inst "2026-12-18" :claim/basis ["The user chose Postgres in chat."]}]}})

(deftest a-backfilled-confirmation-is-dated-when-it-was-said
  (with-session
    (fn [root dir]
      (let [f (str (io/file root "llm-1.edn")) store (session/store-path dir "decisions")
            log #(slurp (io/file dir "rdf" "inputs.jsonl"))]
        (spit f (pr-str llm-choice))
        (session/record-llm! dir f "M")
        (testing "refused, writing nothing: unparseable, or in the future"
          (let [before (log)]
            (is (thrown-with-msg? Exception #"not an ISO instant"
                                  (session/confirm! store :s.llm.claim/db.postgres {:by "Ann" :model "M" :basis "postgres" :said-at "yesterday"})))
            (is (thrown-with-msg? Exception #"in the future"
                                  (session/confirm! store :s.llm.claim/db.postgres {:by "Ann" :model "M" :basis "postgres" :said-at "2999-01-01T00:00:00Z"})))
            (is (= before (log)))))
        (session/confirm! store :s.llm.claim/db.postgres {:by "Ann" :model "M" :basis "postgres" :said-at "2026-12-12T14:35:00Z"})
        (let [at #(get-in (into {} (map (juxt :name identity)) (rs/reifiers store))
                          [:s.llm.claim/db.postgres.confirmed-by-Ann :annotations :claim/at])]
          (is (= #inst "2026-12-12T14:35:00Z" (at)) "the message's time, not now")
          (session/rebuild! dir)
          (is (= #inst "2026-12-12T14:35:00Z" (at)) "and so after a rebuild"))))))

;; R8 findings (#=test): each fails until its defect is fixed.

(deftest control-in-label-a-select-or-button-inside-a-label-keeps-its-options
  (testing "html-channel's kit example: a select inside a label (the ns doc: a select's options are options)"
    (is (= {"5" {:description "5 min"} "15" {:description "15 min"}}
           (get-in (sidecar/questions (str "<div data-question=\"t\"><label>TTL for entries <select data-decision=\"t\">"
                                           "<option value=\"5\">5 min</option><option value=\"15\">15 min</option></select></label></div>"))
                   ["t" :options]))))
  (testing "a button with data-choice inside a label"
    (is (= {"x" {:description "X"}}
           (get-in (sidecar/questions "<section data-question=\"a\"><h2>A?</h2><label>Pick <button data-decision=\"a\" data-choice=\"x\">X</button></label></section>")
                   ["a" :options]))))
  (testing "so the reader's pick is drafted as theirs, not left for the LLM"
    (with-session
      (fn [_ dir]
        (spit (io/file dir "k@1.html")
              (str "<div data-question=\"t\"><label>TTL for entries <select data-decision=\"t\">"
                   "<option value=\"5\">5 min</option><option value=\"15\">15 min</option></select></label></div>"))
        (spit (io/file dir "decisions.jsonl")
              (str (json/generate-string {"page" "k" "rev" 1 "id" "t" "value" "15" "at" "2026-12-12T10:00:00Z"}) "\n"
                   (json/generate-string {"page" "k" "rev" 1 "id" "status" "value" "done" "at" "2026-12-12T10:01:00Z"}) "\n"))
        (sidecar/write! dir "k@1" "decisions" #{})
        (let [d (session/write-draft! dir "k" {:by "Ann" :model "M"})]
          (is (empty? (:for-llm d)))
          (is (some #(= :s.k.claim/t.15 (:name %)) (get-in d [:claims "decisions"]))))))))

(deftest gt-in-attribute-a-quoted-greater-than-sign-doesn-t-end-the-tag
  (testing "a label's title holding >: the option's description is the label's text"
    (is (= {"x" {:description "X opt"}}
           (get-in (sidecar/questions "<section data-question=\"a\"><h2>A?</h2><label title=\"open -> fix\"><input type=\"radio\" data-decision=\"a\" value=\"x\"> X opt</label></section>")
                   ["a" :options]))))
  (testing "an input with > in an attribute before its value: still an option"
    (is (= {"x" {:description "X opt"}}
           (get-in (sidecar/questions "<section data-question=\"a\"><h2>A?</h2><label><input title=\"1 > 0\" type=\"radio\" data-decision=\"a\" value=\"x\"> X opt</label></section>")
                   ["a" :options])))))

(deftest headingless-description-a-radio-question-without-heading-isn-t-described-by-its-first-option
  (with-session
    (fn [_ dir]
      (spit (io/file dir "h@1.html")
            (str "<fieldset data-question=\"a\"><legend>Which store?</legend>"
                 "<label><input type=\"radio\" data-decision=\"a\" value=\"x\"> SQLite</label>"
                 "<label><input type=\"radio\" data-decision=\"a\" value=\"y\"> Postgres</label></fieldset>"))
      (let [sc (edn/read-string (slurp (sidecar/write! dir "h@1" "decisions" #{})))]
        (is (not= "SQLite" (get-in sc [:questions "a" :description]))
            "the first option's label is not the question")))))

;; R14 findings (#=test): each fails until its defect is fixed.

(deftest lt-dropped-a-bare-less-than-sign-is-kept-as-text
  (testing "a < that starts no tag is text, as browsers show it"
    (let [qs (sidecar/questions (str "<section data-question=\"a\"><h2>Latency < 5 ms?</h2>"
                                     "<label><input type=\"radio\" data-decision=\"a\" value=\"x\"> x <= 5 ms</label>"
                                     "<label><input type=\"radio\" data-decision=\"a\" value=\"y\"> y</label></section>"))]
      (is (= "Latency < 5 ms?" (get-in qs ["a" :description])))
      (is (= "x <= 5 ms" (get-in qs ["a" :options "x" :description])) "not \"x = 5 ms\""))))

(deftest unclosed-option-an-option-without-its-end-tag-ends-at-the-next
  (let [qs (sidecar/questions (str "<section data-question=\"t\"><h2>T</h2><select data-decision=\"t\">"
                                   "<option value=\"5\">5 min<option value=\"15\">15 min</select></section>"
                                   "<section data-question=\"u\"><h2>U</h2>"
                                   "<label><input type=\"radio\" data-decision=\"u\" value=\"k\"> Keep</label></section>"))]
    (testing "HTML lets </option> be left out: each option is still one"
      (is (= {"5" {:description "5 min"} "15" {:description "15 min"}} (get-in qs ["t" :options]))))
    (testing "and the next question is read as written"
      (is (= "U" (get-in qs ["u" :description])))
      (is (= {"k" {:description "Keep"}} (get-in qs ["u" :options]))))))

(deftest defer-note-dropped-a-deferred-finding-s-note-isn-t-lost
  (with-session
    (fn [_ dir]
      (spit (io/file dir "n@1.html") page-html)
      (spit (io/file dir "decisions.jsonl")
            (str (json/generate-string {"page" "n" "rev" 1 "id" "store" "value" "defer" "at" "2026-12-12T10:00:00Z"}) "\n"
                 (json/generate-string {"page" "n" "rev" 1 "id" "store-note" "value" "after the launch" "at" "2026-12-12T10:00:30Z"}) "\n"
                 (json/generate-string {"page" "n" "rev" 1 "id" "status" "value" "done" "at" "2026-12-12T10:01:00Z"}) "\n"))
      (sidecar/write! dir "n@1" "decisions" #{"defer"})
      (let [d (session/write-draft! dir "n" {:by "Ann" :model "M"})]
        (is (some #{"store"} (:deferred d)))
        (is (re-find #"after the launch" (pr-str d)) "the note reaches the LLM, as live #rdf hands it over")))))

;; R15 findings (#=test): each fails until its defect is fixed.

(def ^:private placeholder-html
  "html-channel's kit example: a select whose first option, value \"\", is its unanswered state."
  (str "<div data-question=\"t\"><h3>TTL</h3><label>TTL for entries <select data-decision=\"t\">"
       "<option value=\"\">choose…</option><option value=\"5\">5 min</option><option value=\"15\">15 min</option>"
       "</select></label></div>"))

(deftest placeholder-option-a-blank-value-is-no-option
  (testing "the kit's placeholder isn't one of the question's options"
    (is (= {"5" {:description "5 min"} "15" {:description "15 min"}}
           (get-in (sidecar/questions placeholder-html) ["t" :options]))))
  (testing "nor is a radio with value \"\""
    (is (= {"x" {:description "X"}}
           (get-in (sidecar/questions (str "<section data-question=\"a\"><h2>A</h2>"
                                           "<label><input type=\"radio\" data-decision=\"a\" value=\"\"> None</label>"
                                           "<label><input type=\"radio\" data-decision=\"a\" value=\"x\"> X</label></section>"))
                   ["a" :options]))))
  (testing "so no \"choose…\" option is recorded as offered"
    (with-session
      (fn [_ dir]
        (spit (io/file dir "k@1.html") placeholder-html)
        (spit (io/file dir "decisions.jsonl")
              (str (json/generate-string {"page" "k" "rev" 1 "id" "t" "value" "15" "at" "2026-12-12T10:00:00Z"}) "\n"
                   (json/generate-string {"page" "k" "rev" 1 "id" "status" "value" "done" "at" "2026-12-12T10:01:00Z"}) "\n"))
        (sidecar/write! dir "k@1" "decisions" #{})
        (let [d (session/write-draft! dir "k" {:by "Ann" :model "M"})]
          (is (some #(= :s.k.claim/t.15 (:name %)) (get-in d [:claims "decisions"])))
          (is (not-any? #(= "choose…" (:description %)) (get-in d [:entities "decisions"])))
          (is (not-any? #(= :s.k.claim/t. (:name %)) (get-in d [:claims "decisions"]))))))))

;; R16 (#=test): the blank-value rule's edges, all passing.

(deftest placeholder-option-edges
  (testing "a placeholder without its end tag, outside a label"
    (is (= {"5" {:description "5 min"}}
           (get-in (sidecar/questions (str "<section data-question=t><h2>T</h2><select data-decision=t>"
                                           "<option value=\"\">choose…<option value=5>5 min</select></section>"))
                   ["t" :options]))))
  (testing "a blank radio named by a label's for=, and a button with data-choice \"\""
    (is (= {"x" {:description "X opt"}}
           (get-in (sidecar/questions (str "<section data-question=a><h2>A</h2><input id=n type=radio data-decision=a value=\"\">"
                                           "<label for=n>None</label><input id=m type=radio data-decision=a value=x><label for=m>X opt</label></section>"))
                   ["a" :options])))
    (is (= {"y" {:description "Yes"}}
           (get-in (sidecar/questions (str "<section data-question=g><h2>G</h2><button data-decision=g data-choice=\"\">Nothing</button>"
                                           "<button data-decision=g data-choice=y>Yes</button></section>"))
                   ["g" :options]))))
  (testing "only \"\" is blank: a value of spaces is still an option"
    (is (= #{" " "x"}
           (set (keys (get-in (sidecar/questions (str "<section data-question=a><h2>A</h2><label><input type=radio data-decision=a value=\" \"> Blank</label>"
                                                      "<label><input type=radio data-decision=a value=x> X</label></section>"))
                              ["a" :options])))))))

(def ^:private several-html
  "<main><section data-question=\"top\" data-max=\"2\" data-rank>
  <h2>Rank them</h2>
  <label><input type=\"checkbox\" data-decision=\"top\" value=\"a\"> Alpha</label>
  <label><input type=\"checkbox\" data-decision=\"top\" value=\"b\"> Beta</label></section>
<section data-question=\"any\" title=\"no data-rank here\"><h2>Any</h2>
  <label><input type=\"checkbox\" data-decision=\"any\" value=\"a\"> Alpha</label>
  <label><input type=\"checkbox\" data-decision=\"any\" value=\"none\" data-none> None</label></section>
<section data-question=\"sev\"><h2>How much does each matter?</h2>
  <table data-rate=\"sev\" data-scale=\"must  skip\"><thead><tr><th>Finding</th><th>Where</th></tr></thead>
  <tbody><tr data-item=\"crash\"><td>Crash on <b>empty</b> input</td><td>draft.clj</td></tr>
  <tr data-item=\"typo\"><th>Typo</th><td>README</td></tr></tbody></table></section>
<section data-question=\"li\"><h2>Rate</h2><ul data-rate=\"li\" data-scale=\"yes no\"><li data-item=\"one\">First <i>one</i></li></ul></section></main>")

(deftest several-answers-are-read-from-the-page
  (let [qs (sidecar/questions several-html)]
    (is (= [true nil] (map #(get-in qs [% :ranked]) ["top" "any"])) "data-rank in another attribute's value isn't one")
    (is (= #{"a" "none"} (set (keys (get-in qs ["any" :options])))))
    (is (= {:description "How much does each matter?"
            :options {"must" {:description "Must"} "skip" {:description "Skip"}}
            :items {"crash" {:description "Crash on empty input"} "typo" {:description "Typo"}}}
           (get qs "sev")) "a row is named by its first cell")
    (is (= {"one" {:description "First one"}} (get-in qs ["li" :items])))))

(deftest a-backfilled-ranking-and-rating-record
  (with-session
    (fn [_ dir]
      (spit (io/file dir "p@1.html") several-html)
      (spit (io/file dir "decisions.jsonl")
            (apply str (for [[id v] [["top" ["b" "a"]] ["sev.crash" "must"] ["status" "done"]]]
                         (str (json/generate-string {"page" "p" "rev" 1 "id" id "value" v "at" "2026-12-26T10:00:00Z"}) "\n"))))
      (sidecar/write! dir "p@1" "decisions" #{"defer"})
      (is (= ["any" "li.one" "sev.typo"] (:deferred (session/write-draft! dir "p" {:by "Ann" :model "M"}))))
      (session/record-page! dir "p")
      (let [rs (rs/reifiers (session/store-path dir "decisions"))]
        (is (= #{:s.p.claim/top.b :s.p.claim/top.a :s.p.claim/sev-crash.must}
               (set (for [r rs :when (= :person (get-in r [:annotations :claim/origin]))] (:name r)))))))))
