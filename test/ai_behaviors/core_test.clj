(ns ai-behaviors.core-test
  (:require [ai-behaviors.core :as core]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- write-behavior!
  "Behavior `name` under `root`, with each of `files` (filename → contents)."
  [root name files]
  (let [dir (fs/path root name)]
    (fs/create-dirs dir)
    (doseq [[filename contents] files]
      (spit (fs/file dir filename) contents))))

(defn- with-roots
  "Calls `f` with a hand-built context over fresh `local` and `repo` roots."
  [f]
  (let [tmp (fs/create-temp-dir)
        local (str (fs/path tmp "local"))
        repo (str (fs/path tmp "repo"))]
    (try
      (fs/create-dirs local)
      (fs/create-dirs repo)
      (f {:roots [local repo]} local repo)
      (finally (fs/delete-tree tmp)))))

(deftest tagline-test
  (with-roots
    (fn [ctx _ repo]
      (write-behavior! repo "ct" {"prompt.md" "# #ct — Category Theory\n\n  Name the structure.  \nMore."})
      (write-behavior! repo "deep" {"prompt.md" "# #deep — Deep\nGo beneath."})
      (write-behavior! repo "bare" {"prompt.md" "# #bare — Bare Title"})
      (testing "title prefixed when it says more than the name"
        (is (= "Category Theory: Name the structure." (core/tagline ctx "ct"))))
      (testing "title dropped when it only restates the name"
        (is (= "Go beneath." (core/tagline ctx "deep"))))
      (testing "title alone when there is no body"
        (is (= "Bare Title" (core/tagline ctx "bare"))))
      (testing "CRLF line endings"
        (write-behavior! repo "crlf" {"prompt.md" "# #crlf — Carriage Return\r\n\r\nTagline.\r\n"})
        (is (= "Carriage Return: Tagline." (core/tagline ctx "crlf"))))
      (testing "nil without a prompt.md"
        (is (nil? (core/tagline ctx "missing")))))))

(deftest behavior-names-test
  (with-roots
    (fn [ctx local repo]
      (write-behavior! repo "deep" {"prompt.md" "# #deep — Deep\nRepo."})
      (write-behavior! local "deep" {"prompt.md" "# #deep — Deep\nLocal."})
      (write-behavior! repo "Code" {"compose" "#=code"})
      (write-behavior! repo ".hidden" {"prompt.md" "# #hidden"})
      (fs/create-dirs (fs/path repo "empty"))
      (is (= ["Code" "deep"] (core/behavior-names ctx))
          "sorted, shadowed names once, dot-dirs and dirs without behavior files skipped"))))

(deftest catalog-test
  (with-roots
    (fn [ctx _ repo]
      (write-behavior! repo "=code" {"prompt.md" "# #=code — Code\nShip it."})
      (write-behavior! repo "Code" {"compose" "#=code\n  #deep\n"})
      (write-behavior! repo "deep" {"prompt.md" "# #deep — Deep\nGo beneath."})
      (is (= (str "<behavior-catalog>\n"
                  core/catalog-intro "\n"
                  "## Modes\n#=code — Ship it.\n"
                  "## Composites\n#Code → #=code #deep\n"
                  "## Modifiers\n#deep — Go beneath.\n"
                  "</behavior-catalog>")
             (core/catalog ctx))))))

(defn- injection [ctx tags]
  (core/injection-context ctx (core/expand-tags ctx tags)))

(defn- block [text tag]
  (second (re-find (re-pattern (str "(?s)<" tag ">(.*?)</" tag ">")) text)))

(deftest catalog-marker-test
  (with-roots
    (fn [ctx local repo]
      (write-behavior! repo "=route" {"prompt.md" "# #=route — Route\nRecommend." "catalog" ""})
      (write-behavior! repo "=code" {"prompt.md" "# #=code — Code\nShip it."})
      (write-behavior! repo "lens" {"prompt.md" "# #lens — Lens\nLook." "catalog" ""})
      (write-behavior! repo "deep" {"prompt.md" "# #deep — Deep\nGo beneath."})
      (testing "a marked mode carries the catalog inside <operating-mode>"
        (is (str/includes? (block (injection ctx ["#=route"]) "operating-mode")
                           "<behavior-catalog>")))
      (testing "a marked modifier carries it inside <behavior-modifiers>"
        (let [text (injection ctx ["#=code" "#lens"])]
          (is (not (str/includes? (block text "operating-mode") "<behavior-catalog>")))
          (is (str/includes? (block text "behavior-modifiers") "<behavior-catalog>"))))
      (testing "no marker, no catalog"
        (is (not (str/includes? (injection ctx ["#=code" "#deep"]) "<behavior-catalog>"))))
      (testing "several marked behaviors inject it once, on the mode first"
        (let [text (injection ctx ["#=route" "#lens"])]
          (is (= 1 (count (re-seq #"<behavior-catalog>\n" text))))
          (is (str/includes? (block text "operating-mode") "<behavior-catalog>\n"))))
      (testing "a shadow without the marker drops the catalog"
        (write-behavior! local "=route" {"prompt.md" "# #=route — Route\nRecommend."})
        (is (not (str/includes? (injection ctx ["#=route"]) "<behavior-catalog>")))))))

(deftest parse-subagents-test
  (testing "repeat and comma forms accumulate to the same tags"
    (is (= (core/parse-subagents "#:a:challenge #:a:deep")
           (core/parse-subagents "#:a:challenge,deep")
           {:agents [{:name "a" :tags ["#challenge" "#deep"]}]
            :combine {:agents ["a"] :tags ["#all"]}
            :on-call {:agents [] :groups []}})))
  (testing "combinator: agents in written order, tags stacked over the same set"
    (is (= {:agents [{:name "a" :tags ["#challenge"]} {:name "b" :tags []}]
            :combine {:agents ["a" "b"] :tags ["#diff" "#deep"]}
            :on-call {:agents []
                      :groups [{:token "#::c:all" :agents [{:name "c" :tags []}] :tags ["#all"]}]}}
           (core/parse-subagents "#:a:challenge #::a+b:diff #::b+a:deep,diff #::c:all"))))
  (testing "only the combine group is spawned; tagged agents outside it are on call"
    (is (= {:agents [{:name "a" :tags ["#challenge"]}]
            :combine {:agents ["a"] :tags ["#diff"]}
            :on-call {:agents [{:name "b" :tags ["#steel-man"]}] :groups []}}
           (core/parse-subagents "#:a:challenge #:b:steel-man #::a:diff"))))
  (testing "agents keep first-appearance order past eight names"
    (let [names (map #(str "n" %) (range 12))]
      (is (= names (map :name (:agents (core/parse-subagents
                                         (str/join " " (map #(str "#:" % ":deep") names)))))))))
  (testing "not hashtags, and inert after a non-space"
    (is (= [] (core/parse-hashtags "#:a:challenge #::a+b:diff")))
    (is (nil? (core/parse-subagents "https://x.com#:a:deep x#::a:diff plain #Code")))))

(deftest subagents-context-test
  (with-roots
    (fn [ctx _ repo]
      (write-behavior! repo "challenge" {"prompt.md" "# #challenge — Challenge\nAttack."})
      (write-behavior! repo "=code" {"prompt.md" "# #=code — Code\nShip."})
      (write-behavior! repo "diff" {"prompt.md" "# #diff — Diff\nDisagreements."})
      (let [{:keys [text missing]}
            (core/subagents-context ctx (core/parse-subagents "#:a:challenge,=code,nope #::a+b:diff,zz"))]
        (testing "agent text is the full injection; combine has blocks only"
          (is (str/includes? text (str "<agent name=\"a\">\n"
                                       (core/injection-context ctx (core/expand-tags ctx ["#challenge" "#=code"]))
                                       "\n</agent>")))
          (is (str/includes? text (str "<combine agents=\"a b\">\n"
                                       (str/join "\n" core/combine-instruction) "\n"
                                       "<behavior-modifiers>\n# #diff — Diff\nDisagreements.\n</behavior-modifiers>\n"
                                       "</combine>\n</subagents>"))))
        (testing "an untagged agent gets an empty block"
          (is (str/includes? text "<agent name=\"b\">\n</agent>")))
        (testing "unknown tags named by agent and combine"
          (is (= ["a:#nope" "combine:#zz"] missing))))
      (testing "prompt-injection: main injection, then the block"
        (let [main (core/injection-context ctx (core/expand-tags ctx ["#=code"]))
              block (:text (core/subagents-context ctx (core/parse-subagents "#:a:challenge")))]
          (is (= (str main "\n" block) (core/prompt-injection ctx "#=code #:a:challenge")))
          (is (= block (core/prompt-injection ctx "#:a:challenge")))
          (is (nil? (core/prompt-injection ctx "no tags"))))))))

(deftest parse-pipeline-test
  (testing "no #> token"
    (is (nil? (core/parse-pipeline "#Code #:a:challenge")))
    (is (nil? (core/parse-pipeline "x#>Test https://x.com#>Test"))))
  (testing "stages and cap"
    (let [p (core/parse-pipeline "#>Test>Review>Code*3 task")]
      (is (= "#>Test>Review>Code*3" (:token p)))
      (is (= [{:label "Test" :kind :tags :tags ["#Test"]}
              {:label "Review" :kind :tags :tags ["#Review"]}
              {:label "Code" :kind :tags :tags ["#Code"]}]
             (:stages p)))
      (is (= 3 (:cap p))))
    (is (= core/default-pipeline-cap (:cap (core/parse-pipeline "#>Test>Review*"))))
    (is (nil? (:cap (core/parse-pipeline "#>Test>Review"))))
    (is (= 0 (:cap (core/parse-pipeline "#>Test*0"))))
    (is (< core/max-pipeline-cap (:cap (core/parse-pipeline "#>Test*99999999999999999999")))))
  (testing "comma tags and blank stages"
    (is (= [{:label "Review,challenge" :kind :tags :tags ["#Review" "#challenge"]}
            {:label "Code" :kind :tags :tags ["#Code"]}]
           (:stages (core/parse-pipeline "#>Review,challenge>>Code")))))
  (testing "a #: name wins over a behavior of the same name"
    (is (= {:label "Review" :kind :agent :name "Review" :tags ["#Code"]}
           (second (:stages (core/parse-pipeline "#:Review:Code #>Test>Review")))))
    (is (= :tags (:kind (second (:stages (core/parse-pipeline "#>Test>Review")))))))
  (testing "a group merges by its #:: tokens over the same set, else #all"
    (let [g (second (:stages (core/parse-pipeline
                              "#:r1:challenge #::r2+r1:diff #::r1+r2:deep #>Test>r1+r2")))]
      (is (= :group (:kind g)))
      (is (= [{:name "r1" :tags ["#challenge"]} {:name "r2" :tags []}] (:agents g)))
      (is (= ["#diff" "#deep"] (:merge-tags g))))
    (is (= ["#all"] (:merge-tags (second (:stages (core/parse-pipeline "#>Test>a+b")))))))
  (testing "one pipeline per prompt; agents and groups no stage uses are on call"
    (let [p (core/parse-pipeline "#:r:Review #:x:deep #::q+r:all #>Test>r #>Code")]
      (is (= ["#>Code"] (:ignored p)))
      (is (= {:agents [{:name "x" :tags ["#deep"]}]
              :groups [{:token "#::q+r:all"
                        :agents [{:name "q" :tags []} {:name "r" :tags ["#Review"]}]
                        :tags ["#all"]}]}
             (:on-call p))))))

(def ^:private spike-instruction-lines
  "The first two <pipeline> lines exactly as the e2e spike rendered and measured
  them (ai/spike/pipeline-hook-e2e.finding.md, Method)."
  ["For this prompt only: run the stages below in order, each as a fresh subagent, one at a time: start a stage only after the previous one has returned. A later prompt runs a pipeline only through its own #> token."
   "Each spawn prompt starts with that stage's text between <stage> and </stage>, copied character for character, then this prompt's task, then the previous stage's full output under \"Previous stage output:\", copied character for character, never a summary. Wait for each subagent's full result before going on."])

(deftest pipeline-context-test
  (with-roots
    (fn [ctx _ repo]
      (write-behavior! repo "=test" {"prompt.md" "# #=test — Test\nBreak."})
      (write-behavior! repo "=code" {"prompt.md" "# #=code — Code\nShip."})
      (write-behavior! repo "triage" {"prompt.md" "# #triage — Triage\nBlocking or not."})
      (write-behavior! repo "challenge" {"prompt.md" "# #challenge — Challenge\nAttack."})
      (write-behavior! repo "diff" {"prompt.md" "# #diff — Diff\nDisagreements."})
      (let [render #(core/pipeline-context ctx (core/parse-pipeline %))
            lines #(set (str/split-lines (:text (render %))))]
        (testing "instruction lines keep the spike's measured wording"
          (is (= (into ["<pipeline>"] spike-instruction-lines)
                 (take 3 (str/split-lines (:text (render "#>=test>=code")))))))
        (testing "a single stage's text is its tags' full injection"
          (is (str/includes? (:text (render "#>=test>=code"))
                             (str "<stage n=\"1\" name=\"=test\">\n"
                                  (core/injection-context ctx (core/expand-tags ctx ["#=test"]))
                                  "\n</stage>"))))
        (testing "the checker counts loop runs and is the only stage that pauses"
          (let [ls (lines "#>=test>triage>=code*2")]
            (is (contains? ls "Loop: after the last stage, start again from the first. Stage 2 (triage) runs at most 2 times; its run number 2 is the last stage of the pipeline. Stop earlier when stage 2 (triage) reports no blocking findings. Before each round, write \"Round\" and its number."))
            (is (some #(str/includes? % "If a stage carrying #triage reports a blocking finding") ls))
            (is (some #(str/includes? % "Exception: when the pipeline's last stage reports blocking findings, do not ask") ls))))
        (testing "no checker: *N counts rounds and nothing pauses"
          (let [ls (lines "#>=code>=test*")]
            (is (contains? ls "Loop: after the last stage, start again from the first, for at most 3 rounds. Before each round, write \"Round\" and its number."))
            (is (contains? ls "Decisions: each stage's findings go to the next stage as accepted; do not pause for the user."))))
        (testing "one pass with a checker stops early on a clean checker"
          (is (contains? (lines "#>=test>triage") "Stop early when stage 2 (triage) reports no blocking findings.")))
        (testing "a group stage holds its agents and a blocks-only combine"
          (let [text (:text (render "#:r1:challenge #:r2:triage #::r1+r2:diff #>=test>r1+r2>=code"))]
            (is (str/includes? text core/pipeline-group-instruction))
            (is (str/includes? text (str "<stage n=\"2\" name=\"r1+r2\">\n<agent name=\"r1\">\n"
                                         (core/injection-context ctx (core/expand-tags ctx ["#challenge"]))
                                         "\n</agent>")))
            (is (str/includes? text (str "<combine agents=\"r1 r2\">\n" core/pipeline-combine-instruction "\n"
                                         "<behavior-modifiers>\n# #diff — Diff\nDisagreements.\n</behavior-modifiers>\n"
                                         "</combine>\n</stage>")))
            (is (str/includes? text "Stop early when stage 2 (r1+r2) reports no blocking findings.")
                "a group member carrying #triage makes the group the checker")))
        (testing "refusals: no :text, a :problem, unknown tags still listed"
          (is (= {:text nil :missing ["stage2:#nope"] :problem "stage 2 has no known behavior"}
                 (render "#>=test>nope")))
          (is (= "stage 2's agent a has no known behavior" (:problem (render "#>=test>a+b")))
              "an untagged group member is named")
          (is (= "stage 2's agent r2 has no known behavior"
                 (:problem (render "#:r1:challenge #>=test>r1+r2")))
              "one untagged member refuses the group")
          (is (= "*N needs N from 1 to 999" (:problem (render "#>=test*0"))))
          (is (= "it has no stages" (:problem (render "#>>"))))
          (is (= ["stage1:#zz" "r1:#nope" "stage2:combine:#qq"]
                 (:missing (render "#:r1:challenge,nope #:r2:diff #::r1+r2:qq #>=test,zz>r1+r2")))))
        (testing "prompt-injection: a #> token claims the prompt from #: tokens"
          (let [block (:text (render "#:a:challenge #>=test>a"))]
            (is (= (:text (render "#:a:challenge #:b:diff #>=test>a"))
                   (core/prompt-injection ctx "#:a:challenge #:b:diff #>=test>a")))
            (is (= (str (core/injection-context ctx (core/expand-tags ctx ["#=code"])) "\n" block)
                   (core/prompt-injection ctx "#=code #:a:challenge #>=test>a")))
            (is (nil? (core/prompt-injection ctx "#:a:challenge #>=test>nope"))
                "a refused pipeline injects nothing, not the subagents")))))))

;; --- On-call agents ------------------------------------------------------------

(def ^:private design-check-on-call-lines
  "The <on-call> instruction lines as the design check measured them
  (ai/spike/oncall-design-check.finding.md, Method), without the guard
  sentence the design dropped (D4)."
  ["You may also spawn the agents below as subagents, at your own judgement, for as long as this pipeline runs, including after a pause: before, between or after its stages, as often as you find useful, or never. Only you spawn them; the stages don't."
   "Each spawn prompt starts with that agent's text between <agent> and </agent>, copied character for character, then what you want it to do."
   "A <group> below is called whole: spawn each of its agents as a fresh subagent, in parallel, each spawn prompt as above; after every one has returned, merge their outputs following the text in its <combine>."
   "Their output is yours to use: pass any of it on to a stage, or not."
   "In your final reply, write one line per agent or group below: whether you called it, how many times, and why."
   "The blocks inside <agent> and <combine> are not yours: they don't replace your own operating mode, modifiers or framework."])

(defn- on-call-lines
  "The instruction lines of the <on-call> section in `text`: those before its
  first <spawn>, <agent> or <group>."
  [text]
  (->> (str/split-lines (second (re-find #"(?s)<on-call>\n(.*)</on-call>" text)))
       (take-while #(not (re-find #"^<(spawn|agent|group)" %)))
       vec))

(deftest on-call-parse-test
  (testing "pipeline: an agent no stage names (design check, condition A)"
    (is (= {:agents [{:name "edges" :tags ["#boundary"]}] :groups []}
           (:on-call (core/parse-pipeline "#>Code>Review #:edges:boundary")))))
  (testing "pipeline: a #:: no group stage has is a group; its members are on call only in it (condition G)"
    (is (= {:agents []
            :groups [{:token "#::r1+r2:diff"
                      :agents [{:name "r1" :tags ["#Review" "#challenge"]}
                               {:name "r2" :tags ["#Review" "#steel-man"]}]
                      :tags ["#diff"]}]}
           (:on-call (core/parse-pipeline
                      "#>Code>Test #:r1:Review,challenge #:r2:Review,steel-man #::r1+r2:diff")))))
  (testing "pipeline: a group's merge stacks every #:: over its set"
    (is (= ["#diff" "#deep"]
           (:tags (first (:groups (:on-call (core/parse-pipeline "#>Code #::a+b:diff #::b+a:deep")))))))
    (is (= ["strong"]
           (:models (first (:groups (:on-call (core/parse-pipeline "#>Code #::a+b:diff,@strong")))))))
    (is (= {:agents [] :groups []} (:on-call (core/parse-pipeline "#:a:x #::a+b:all #>Code>a+b")))
        "a group stage's #:: is used"))
  (testing "subagents: a tagged agent outside the spawned group"
    (is (= {:agents [{:name "c" :tags ["#z"]}] :groups []}
           (:on-call (core/parse-subagents "#:a:x #:b:y #:c:z #::a+b:diff")))))
  (testing "subagents: a #:: over another set is an on-call group"
    (is (= {:agents []
            :groups [{:token "#::b+c:all"
                      :agents [{:name "b" :tags ["#y"]} {:name "c" :tags ["#z"]}]
                      :tags ["#all"]}]}
           (:on-call (core/parse-subagents "#:a:x #:b:y #:c:z #::a+b:diff #::b+c:all")))))
  (testing "subagents without a combinator: every agent spawned, none on call"
    (is (= {:agents [] :groups []} (:on-call (core/parse-subagents "#:a:x #:b:y")))))
  (testing "on-call agents keep the order of their first token"
    (is (= ["zz" "aa" "mm"]
           (map :name (:agents (:on-call (core/parse-subagents
                                          "#:s:deep #:zz:deep #:aa:deep #:mm:deep #:zz:x #::s:all"))))))))

(deftest on-call-section-test
  (with-roots
    (fn [ctx _ repo]
      (doseq [[name text] [["=code" "Ship."] ["=review" "Look."] ["=test" "Break."]
                           ["boundary" "Edges."] ["challenge" "Attack."] ["steel-man" "Strengthen."]
                           ["diff" "Disagreements."]]]
        (write-behavior! repo name {"prompt.md" (str "# #" name "\n" text)}))
      (let [pipeline #(core/pipeline-context ctx (core/parse-pipeline %))
            subagents #(core/subagents-context ctx (core/parse-subagents %))
            group-prompt "#>=code>=test #:r1:=review,challenge #:r2:=review,steel-man #::r1+r2:diff"]
        (testing "the measured lines, the group line only with a group"
          (is (= design-check-on-call-lines (on-call-lines (:text (pipeline group-prompt)))))
          (is (= (vec (remove #(str/starts-with? % "A <group>") design-check-on-call-lines))
                 (on-call-lines (:text (pipeline "#>=code>=review #:edges:boundary"))))))
        (testing "the section is the block's last child"
          (is (str/ends-with? (:text (pipeline "#>=code>=review #:edges:boundary")) "</on-call>\n</pipeline>"))
          (is (str/ends-with? (:text (subagents "#:a:challenge #:b:diff #::a:all")) "</on-call>\n</subagents>")))
        (testing "inside <subagents>, the first line leaves the on-call agents out"
          (is (= core/subagents-on-call-first-line
                 (second (str/split-lines (:text (subagents "#:a:challenge #:b:diff #::a:all"))))))
          (is (= (first core/subagents-instruction)
                 (second (str/split-lines (:text (subagents "#:a:challenge #:b:diff #::a+b:all"))))))
          (is (= (first core/subagents-instruction)
                 (second (str/split-lines (:text (subagents "#:a:challenge #:x:nope #::a:all")))))
              "nothing left on call: today's line"))
        (testing "inside <subagents>, the wording fits a block without stages"
          (is (= ["You may also spawn the agents below as subagents, at your own judgement, for this prompt: before, while or after the agents above run, as often as you find useful, or never. Only you spawn them; the agents above don't."
                  "Each spawn prompt starts with that agent's text between <agent> and </agent>, copied character for character, then what you want it to do."
                  "Their output is yours to use: use any of it in your merge, or not."
                  "In your final reply, write one line per agent or group below: whether you called it, how many times, and why."
                  "The blocks inside <agent> and <combine> are not yours: they don't replace your own operating mode, modifiers or framework."]
                 (on-call-lines (:text (subagents "#:a:challenge #:b:diff #::a:all"))))))
        (testing "an agent's text is its full injection; a group's combine has blocks only"
          (let [text (:text (pipeline group-prompt))]
            (is (str/includes? (:text (pipeline "#>=code #:edges:boundary"))
                               (str "<agent name=\"edges\">\n"
                                    (core/injection-context ctx (core/expand-tags ctx ["#boundary"]))
                                    "\n</agent>\n</on-call>")))
            (is (str/includes? text (str "<group agents=\"r1 r2\">\n<agent name=\"r1\">\n"
                                         (core/injection-context ctx (core/expand-tags ctx ["#=review" "#challenge"]))
                                         "\n</agent>")))
            (is (str/includes? text (str "<combine agents=\"r1 r2\">\n" core/pipeline-combine-instruction "\n"
                                         "<behavior-modifiers>\n# #diff\nDisagreements.\n</behavior-modifiers>\n"
                                         "</combine>\n</group>\n</on-call>")))))
        (testing ":on-call names the units offered, for notices"
          (is (= ["edges" "#::r1+r2:diff"]
                 (:on-call (pipeline "#>=code #:edges:boundary #:r1:challenge #:r2:steel-man #::r1+r2:diff"))))
          (is (= ["On call: edges" "On call: #::r1+r2:diff"]
                 (core/on-call-notices ["edges" "#::r1+r2:diff"]))))
        (testing "nothing on call: no section, no :on-call"
          (let [result (pipeline "#:a:challenge #>=code>a")]
            (is (not (str/includes? (:text result) "<on-call>")))
            (is (not (contains? result :on-call)))))
        (testing "an agent with no known behavior is left out, and so is a group holding one"
          (let [result (pipeline "#>=code #:x:nope #::y+z:diff")]
            (is (not (str/includes? (:text result) "<on-call>")))
            (is (= ["x:#nope"] (:missing result)))
            (is (= ["Ignored agent x: no known behavior"
                    "Ignored #::y+z:diff: agents y, z have no known behavior"]
                   (:warnings result))))
          (is (= ["Ignored #::y+r1:diff: agent y has no known behavior"]
                 (:warnings (pipeline "#>=code #:r1:challenge #::y+r1:diff")))))
        (testing "unknown tags of on-call agents and group merges are listed"
          (is (= ["x:#nope" "r1:#qq" "r1+r2:combine:#zz"]
                 (:missing (pipeline "#>=code #:x:boundary,nope #:r1:challenge,qq #:r2:diff #::r1+r2:zz")))))
        (testing "#EXPLAIN says on-call agents are the main agent's call"
          (let [explained #(core/explain-context ctx [] (core/orchestration-context ctx %))]
            (is (str/includes? (explained "#>=code #:edges:boundary") core/on-call-explain-instruction))
            (is (not (str/includes? (explained "#>=code>=review") core/on-call-explain-instruction)))))))))

;; --- Model tiers ---------------------------------------------------------------

(defn- with-tiers
  "Calls `f` with a context for `host` over fresh roots and a fresh home, whose
  tiers.json holds `config` (a JSON string; nil: no file). The repo root gets
  =code (tier strong), =test (tier cheap), challenge and diff."
  [host config f]
  (with-roots
    (fn [ctx local repo]
      (let [home (str (fs/create-temp-dir))
            xdg (str (fs/path home ".config"))
            tiers-file (str (fs/path xdg "ai-behaviors" "tiers.json"))
            ctx (assoc ctx :host host :home home :xdg xdg :tiers-file tiers-file)]
        (try
          (write-behavior! repo "=code" {"prompt.md" "# #=code — Code\nShip." "tier" "strong\n"})
          (write-behavior! repo "=test" {"prompt.md" "# #=test — Test\nBreak." "tier" " cheap "})
          (write-behavior! repo "challenge" {"prompt.md" "# #challenge — Challenge\nAttack."})
          (write-behavior! repo "diff" {"prompt.md" "# #diff — Diff\nDisagreements."})
          (when config
            (fs/create-dirs (fs/parent tiers-file))
            (spit tiers-file config))
          (f ctx local repo)
          (finally (fs/delete-tree home)))))))

(def ^:private tiers-json
  "{\"tiers\":[\"strong\",\"cheap\"],\"default\":null,
    \"hosts\":{\"claude-code\":{\"strong\":\"opus\",\"cheap\":\"haiku\"},
               \"opencode\":{\"strong\":\"openrouter/~anthropic/claude-sonnet-latest\"}}}")

(defn- spawn-lines
  "The `- …` lines of the <spawn> section `prompt` injects, or nil."
  [ctx prompt]
  (some->> (:text (core/orchestration-context ctx prompt))
           (re-find #"(?s)<spawn>\n.*?\n</spawn>")
           str/split-lines
           (filter #(str/starts-with? % "- "))
           vec))

(deftest model-ref-parse-test
  (testing "@x is a list item, kept out of the tags"
    (is (= {:name "a" :tags ["#Review" "#deep"] :models ["strong"]}
           (first (:agents (core/parse-subagents "#:a:Review,@strong,deep"))))))
  (testing "provider ids fit; a full stop after the token stays out"
    (is (= ["openrouter/~anthropic/claude-opus-latest"]
           (:models (first (:agents (core/parse-subagents "#:a:Review,@openrouter/~anthropic/claude-opus-latest")))))
        "slash and tilde")
    (is (= ["opus"] (:models (first (:agents (core/parse-subagents "use #:a:Review,@opus."))))))
    (is (= ["#deep"] (:tags (first (:agents (core/parse-subagents "use #:a:deep.")))))
        "a plain tag list still ends before a full stop"))
  (testing "pipeline stages and groups carry @x too"
    (let [p (core/parse-pipeline "#:r1:challenge,@cheap #::r1+r2:diff,@x #>Test,@strong>r1+r2>Code")]
      (is (= {:label "Test" :kind :tags :tags ["#Test"] :models ["strong"]} (first (:stages p))))
      (is (= ["cheap"] (:models (first (:agents (second (:stages p)))))))
      (is (= ["#diff"] (:merge-tags (second (:stages p)))))
      (is (= ["x"] (:merge-models (second (:stages p)))))))
  (testing "a combinator of only @x merges by #all"
    (is (= {:agents ["a" "b"] :tags ["#all"] :models ["x"]}
           (:combine (core/parse-subagents "#:a:deep #::a+b:@x"))))))

(deftest tiers-config-test
  (testing "a default that isn't a tier, and blank or non-string models, are dropped"
    (with-tiers "claude-code" "{\"tiers\":[\"strong\"],\"default\":\"nope\",\"hosts\":{\"eca\":{\"strong\":\" \",\"x\":1},\"claude-code\":{\"strong\":\"opus\"}}}"
      (fn [ctx _ _]
        (is (= {:tiers ["strong"] :default nil :hosts {"eca" {} "claude-code" {"strong" "opus"}}}
               (core/tiers-config ctx))))))
  (testing "malformed: nil tiers, a :problem"
    (doseq [bad ["not json" "[]" "{\"tiers\":[]}" "{\"tiers\":[1]}" "{\"tiers\":[\"a b\"]}" "{\"tiers\":[\"x/y\"]}" "{\"tiers\":[\"a\"],\"default\":2}" "{\"tiers\":[\"a\"],\"hosts\":[]}"]]
      (with-tiers "claude-code" bad
        (fn [ctx _ _]
          (is (str/includes? (:problem (core/tiers-config ctx)) "not a valid tiers config") bad)))))
  (testing "missing: nil"
    (with-tiers "claude-code" nil (fn [ctx _ _] (is (nil? (core/tiers-config ctx)))))))

(deftest resolve-spawn-test
  (with-tiers "claude-code" tiers-json
    (fn [ctx local _]
      (testing "precedence: @x, then the strongest tier file, then default, then nothing"
        (is (= ["- a: subagent type aib-cheap; report: a → cheap → haiku (from @cheap)"
                "- b: subagent type aib-strong; report: b → strong → opus (from #=code)"
                "- c: general full-tool subagent, no model override; report: c → inherited (no tier)"]
               (spawn-lines ctx "#:a:=code,@cheap #:b:=test,=code #:c:challenge"))
            "strong beats cheap whatever the order; @cheap beats both"))
      (testing "an exact model: Claude Code aliases only"
        (is (= ["- a: general full-tool subagent with model fable; report: a → fable (from @fable)"
                "- b: general full-tool subagent, no model override; report: b → inherited (@claude-opus-5-5 is not a tier, and claude-code takes only sonnet, opus, haiku, fable)"]
               (spawn-lines ctx "#:a:challenge,@fable #:b:challenge,@claude-opus-5-5"))))
      (testing "an exact model the host can't take falls through to the tier file, and says so"
        (is (= ["- a: subagent type aib-strong; report: a → strong → opus (from #=code; @claude-opus-5-5 is not a tier, and claude-code takes only sonnet, opus, haiku, fable)"]
               (spawn-lines ctx "#:a:=code,@claude-opus-5-5"))))
      (testing "a tier name wins over an alias of the same name"
        (with-tiers "claude-code" "{\"tiers\":[\"opus\"],\"hosts\":{\"claude-code\":{\"opus\":\"sonnet\"}}}"
          (fn [ctx2 _ _]
            (is (= ["- a: subagent type aib-opus; report: a → opus → sonnet (from @opus)"]
                   (spawn-lines ctx2 "#:a:challenge,@opus"))))))
      (testing "a user override's tier file beats the repo's"
        (write-behavior! local "=code" {"prompt.md" "# #=code — Code\nMine." "tier" "cheap"})
        (is (= ["- a: subagent type aib-cheap; report: a → cheap → haiku (from #=code)"]
               (spawn-lines (assoc ctx :cache (atom {})) "#:a:=code"))))))
  (testing "default applies when nothing else does; unmapped tiers inherit"
    (with-tiers "opencode" "{\"tiers\":[\"strong\",\"cheap\"],\"default\":\"cheap\",\"hosts\":{\"opencode\":{\"strong\":\"x/y\"}}}"
      (fn [ctx _ _]
        (is (= ["- a: general full-tool subagent, no model override; report: a → inherited (tier cheap from default is not mapped for opencode)"
                "- b: subagent type aib-strong; report: b → strong → x/y (from #=code)"
                "- c: general full-tool subagent, no model override; report: c → inherited (tier cheap from default is not mapped for opencode; @opus is not a tier, and opencode can't set a model per spawn)"]
               (spawn-lines ctx "#:a:challenge #:b:=code #:c:challenge,@opus"))))))
  (testing "no tiers.json: tier files and default do nothing, so no <spawn> at all"
    (with-tiers "claude-code" nil
      (fn [ctx _ _]
        (is (nil? (spawn-lines ctx "#:a:=code #:b:=test")))
        (is (not (str/includes? (:text (core/orchestration-context ctx "#>=test>=code")) "<spawn>")))
        (testing "but an @x still resolves"
          (is (= ["- a: general full-tool subagent with model opus; report: a → opus (from @opus)"]
                 (spawn-lines ctx "#:a:=code,@opus")))))))
  (testing "warnings: a second @x, @x on a merge, a tier not in tiers.json, a bad tiers.json"
    (with-tiers "claude-code" tiers-json
      (fn [ctx _ repo]
        (write-behavior! repo "odd" {"prompt.md" "# #odd — Odd\nOdd." "tier" "huge"})
        (is (= ["a: @opus ignored; one @ per agent"
                "#odd: tier \"huge\" is not in tiers.json"
                "combine: @x ignored; the merge runs in the main agent"]
               (:warnings (core/orchestration-context ctx "#:a:odd,@cheap,@opus #::a:diff,@x"))))
        (is (= ["stage2:combine: @z ignored; the merge runs in the main agent"]
               (:warnings (core/orchestration-context ctx "#:r1:challenge #:r2:diff #::r1+r2:diff,@z #>=test>r1+r2"))))))
    (with-tiers "claude-code" "nope"
      (fn [ctx _ _]
        (is (str/includes? (first (:warnings (core/orchestration-context ctx "#:a:challenge,@opus")))
                           "not a valid tiers config"))
        (is (= ["- a: general full-tool subagent with model opus; report: a → opus (from @opus)"]
               (spawn-lines ctx "#:a:=code,@opus"))
            "a bad tiers.json is no tiers.json"))))
  (testing "a stage of only @x has no known behavior"
    (with-tiers "claude-code" tiers-json
      (fn [ctx _ _]
        (is (= "stage 1 has no known behavior"
               (:problem (core/orchestration-context ctx "#>@strong>=code")))))))
  (testing "no host: nothing is tiered, so no <spawn>, as for a library caller"
    (with-tiers nil tiers-json
      (fn [ctx _ _]
        (is (nil? (spawn-lines ctx "#:a:=code #:b:challenge,@opus")))
        (is (= (:text (core/orchestration-context ctx "#:a:=code"))
               (:text (core/orchestration-context (assoc ctx :tiers-file "/nonexistent" :cache (atom {})) "#:a:=code"))))))))

(deftest spawn-section-test
  (with-tiers "claude-code" tiers-json
    (fn [ctx _ _]
      (let [agents-dir (fs/path (:home ctx) ".claude" "agents")
            text #(:text (core/orchestration-context (assoc ctx :cache (atom {})) %))]
        (testing "placed after the instructions, before the agents; outside every <agent>"
          (let [t (text "#:a:=code #:b:challenge")]
            (is (< (str/index-of t core/subagents-instruction-last)
                   (str/index-of t "<spawn>")
                   (str/index-of t "<agent name=\"a\">")))
            (is (str/includes? t (str "<spawn>\n" (str/join "\n" core/spawn-instruction) "\n- a:")))))
        (testing "a pipeline's section follows its ownership line"
          (let [t (text "#>=test>=code")]
            (is (str/includes? t (str core/pipeline-ownership-instruction "\n<spawn>\n")))
            (is (str/includes? t "- stage 1: subagent type aib-cheap"))
            (is (str/includes? t "- stage 2: subagent type aib-strong"))))
        (testing "group members are named with their stage"
          (is (str/includes? (text "#:r1:=code #:r2:challenge #>=test>r1+r2")
                             "- r1 (stage 2): subagent type aib-strong")))
        (testing "stale: missing, unmarked, or another model; current when marker and model match"
          (is (str/includes? (text "#:a:=code #:b:=test")
                             "Tier agents missing or out of date on claude-code: aib-strong aib-cheap. Tell the user to run ./tiers-sync in the ai-behaviors repo."))
          (fs/create-dirs agents-dir)
          (let [agent! (fn [tier & lines] (spit (fs/file agents-dir (str "aib-" tier ".md")) (str/join "\n" lines)))]
            (agent! "strong" "---" "model: opus" "---")
            (agent! "cheap" "---" core/tier-agent-marker "model: sonnet" "---")
            (is (str/includes? (text "#:a:=code #:b:=test") "out of date on claude-code: aib-strong aib-cheap."))
            (agent! "strong" "---" core/tier-agent-marker "model: opus" "---")
            (agent! "cheap" "---" core/tier-agent-marker "model: haiku" "---")
            (is (not (str/includes? (text "#:a:=code #:b:=test") "Tier agents missing")))))))))

(deftest on-call-spawn-test
  (with-tiers "claude-code" tiers-json
    (fn [ctx _ _]
      (let [text (:text (core/orchestration-context
                         ctx "#>=test #:edges:challenge,@strong #:r1:=code #:r2:diff #::r1+r2:diff"))
            on-call (second (re-find #"(?s)(<on-call>.*</on-call>)" text))
            spawn (second (re-find #"(?s)<on-call>.*?(<spawn>.*?</spawn>)" text))]
        (testing "on-call units get their own <spawn>, worded for a spawn that may not happen"
          (is (= (str/join "\n" (concat ["<spawn>"] core/on-call-spawn-instruction
                                        ["- edges: subagent type aib-strong; report: edges → strong → opus (from @strong)"
                                         "- r1 (r1+r2): subagent type aib-strong; report: r1 (r1+r2) → strong → opus (from #=code)"
                                         "- r2 (r1+r2): general full-tool subagent, no model override; report: r2 (r1+r2) → inherited (no tier)"
                                         "Tier agents missing or out of date on claude-code: aib-strong. Tell the user to run ./tiers-sync in the ai-behaviors repo."
                                         "</spawn>"]))
                 spawn)))
        (testing "the stage's <spawn> doesn't list on-call units"
          (is (not (str/includes? (str/replace text on-call "") "edges"))))))))
