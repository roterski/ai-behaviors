(ns ai-behaviors.parity-test
  "First-turn injection must be identical from the Claude Code hook, the ECA
  hook and ai-behaviors.core, for the shipped behaviors in this repo."
  (:require [ai-behaviors.core :as core]
            [ai-behaviors.session :as session]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private repo-dir
  "This repo: two levels above this file's test/ai_behaviors/ dir, wherever the run starts."
  (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))

(def ^:private prompts
  ["" "#nonexistent" "#Spike #nonexistent"
   "#=spike" "#Spike" "#Spike #challenge" "#Spike #falsifiable" "#Spike #Spike" "#=spike #=spike"
   "#Spike #=research" "#=research #Spike" "#Collate #Spike"
   "#=research" "#Research" "#Collate" "#=converge" "#Converge" "#Route"
   "#Frame" "#Design" "#Spec" "#Code" "#Debug" "#Test"
   "#=spike\n#stop" "text #Spike more" "https://x.com#Spike" "#EXPLAIN #Spike"
   "#Spike q → p, then `#Collate a into b`"
   "#=stepback" "#Stepback" "#Stepback #file x"
   "#=refactor" "#Refactor" "#EXPLAIN #Refactor" "#=review"
   "#assumptions" "#proceed" "#Code #proceed" "#Spike #proceed" "#EXPLAIN #proceed"
   "#=tour" "#Tour" "#zoom" "#delta" "#Tour #delta" "#Tour #proceed" "#EXPLAIN #Tour"
   "#html" "#=review #html" "#Design #html" "#EXPLAIN #html"
   "#explorable" "#=research #explorable #html" "#=frame #explorable" "#EXPLAIN #explorable"
   "#statecharts" "#=tour #statecharts #html" "#EXPLAIN #statecharts"
   "#decision-ready" "#Design #html #decision-ready" "#=research #decision-ready" "#EXPLAIN #decision-ready"
   "#=review #decision-ready" "#=test #html #decision-ready"
   "#offline" "#Design #html #offline" "#EXPLAIN #offline"
   ;; subagents: #:NAME:TAGS and #::A+B:TAGS
   "#:a:challenge" "#:a:challenge #:a:deep" "#:a:challenge,deep" "#:a:Research"
   "#:a:=frame,=code" "#:a:nope,challenge" "#:a:Route"
   "#Design #:a:challenge #:b:steel-man #::a+b:diff"
   "#:a:challenge #::a+b:diff" "#::a+b:diff" "#::a+b:diff,deep #::b+a:steel-man"
   "#:a:challenge #::a+b:diff #::c:all" "#:a:challenge #::a:Converge" "#:a:x #::a:nope"
   "x#:a:challenge https://x.com#:a:deep" "#:a:challenge\n#::a:first"
   "#EXPLAIN #:a:challenge" "#EXPLAIN #Spike #:a:challenge #::a:diff"
   "#:a:challenge #:b:steel-man #::a:diff" "#:b:steel-man #::a:diff"
   ;; pipelines: #>A>B*N
   "#>Test>Review>Code" "#>Test>Review>Code*" "#>Test>Review>Code*2" "#>Code>Test*3"
   "#>Review,challenge>Code" "#:Review:Code #>Test>Review" "#Code #>Test>Review*2"
   "#:r1:Review,challenge #:r2:Review,steel-man #::r1+r2:diff #>Test>r1+r2>Code*"
   "#:r1:challenge #:r2:steel-man #>Test>r1+r2" "#:r1:Review,nope #:r2:Code #::r1+r2:zz #>Test,qq>r1+r2"
   "#>Test>Review #>Code" "#:x:deep #::y+z:all #>Test>Review" "#:a:challenge #>Test"
   "#>Test>nope" "#>Test>a+b" "#:r1:challenge #>Test>r1+r2" "#>Test*0" "#>Test*1000" "#>>" "x#>Test https://x.com#>Test"
   "#>Test>Review\n#>Code" "#EXPLAIN #>Test>Review*2" "#EXPLAIN #Spike #>Test>r1+r2"
   "#EXPLAIN #>Test>nope"
   ;; on call: #: agents and #:: sets the block doesn't spawn
   "#>Code>Review #:edges:boundary" "#>Code>Review #:guide:=tour"
   "#>Code>Test #:r1:Review,challenge #:r2:Review,steel-man #::r1+r2:diff"
   "#:a:challenge #:b:steel-man #:c:deep #::a+b:diff"
   "#:a:challenge #:b:steel-man #:c:deep #::a+b:diff #::b+c:all"
   "#:a:challenge #:b:steel-man #:c:deep #::a+b:diff #::c+b:deep #::b+c:zz"
   "#>Code #:x:nope" "#>Code #:x:deep,nope #::y+z:all"
   "#EXPLAIN #>Code #:edges:boundary" "#EXPLAIN #:a:challenge #:b:deep #::a:all"
   ;; on call, edges: overlapping, reordered, single-member and repeated-name groups,
   ;; a tagless member taking its tagged co-member down, a staged agent in an on-call group
   "#:a:challenge #:b:deep #:c:boundary #::a+b:diff #::c+a:all #::b+c:diff"
   "#:a:challenge #:b:deep #::a+b:diff #::b+a:all" "#:a:challenge #:b:deep #::a:diff #::b+b:all #::b:diff"
   "#:a:challenge #:b:deep #::a:all #::b+c:all" "#>Code>r1 #:r1:challenge #:r2:deep #::r1+r2:diff"
   "#>Code>r1+r2 #:r1:challenge #:r2:deep #::r2+r1:diff #::r1+r2:all"
   "#>Code #:z9:deep #:a1:deep #:m5:deep #:a1:challenge" "#>Code\n#:x:deep\n#::y+z:diff"
   "#>Code #:x:deep https://x.com#:y:deep"])

(defn- on-call?
  "Does `prompt` put an agent or group on call? The ECA hook keeps ignoring
  those (README, ECA), so parity skips it for them."
  [ctx prompt]
  (boolean (seq (:on-call (core/orchestration-context ctx prompt)))))

(defn- hook-context
  "additionalContext from hook `script` fed `payload`, with a fresh HOME and XDG dir."
  [script payload]
  (let [home (fs/create-temp-dir)]
    (try
      (let [{:keys [out]} (p/shell {:in (json/generate-string payload)
                                    :out :string :err :string :continue true
                                    :extra-env {"HOME" (str home)
                                                "XDG_CONFIG_HOME" (str (fs/path home ".config"))}}
                                   "bash" (str (fs/path repo-dir "hooks" script)))]
        (when-not (str/blank? out)
          (let [json (json/parse-string out)]
            (or (get-in json ["hookSpecificOutput" "additionalContext"])
                (get json "additionalContext")))))
      (finally (fs/delete-tree home)))))

(defn- core-context [ctx prompt]
  (let [tags (core/parse-hashtags prompt)]
    (if (some #{"#EXPLAIN"} tags)
      (core/explain-context ctx (remove #{"#EXPLAIN"} tags) (core/orchestration-context ctx prompt))
      (core/prompt-injection ctx prompt))))

(deftest first-turn-parity-test
  (is (and (fs/which "bash") (fs/which "jq")) "bash and jq are on PATH")
  (let [home (fs/create-temp-dir)
        ctx (core/context {:repo-dir repo-dir :cwd repo-dir :home (str home)
                           :xdg-config-home (str (fs/path home ".config"))})]
    (try
      (doseq [prompt prompts]
        (testing (pr-str prompt)
          (let [expected (core-context ctx prompt)]
            (is (= expected (hook-context "inject-behaviors.sh"
                                          {:prompt prompt :session_id "parity" :cwd repo-dir}))
                "Claude Code hook")
            (when-not (on-call? ctx prompt)
              (is (= expected (hook-context "eca-inject-behaviors.sh"
                                            {:prompt prompt :chat_id "parity" :workspaces [repo-dir]}))
                  "ECA hook")))))
      (finally (fs/delete-tree home)))))

(defn- hook-second-turn
  "additionalContext from the Claude Code hook for a hashtag-free prompt, after
  `first-prompt` set the session's behaviors, in one fresh HOME."
  [first-prompt]
  (let [home (fs/create-temp-dir)
        run (fn [prompt]
              (:out (p/shell {:in (json/generate-string {:prompt prompt :session_id "parity" :cwd repo-dir})
                              :out :string :err :string :continue true
                              :extra-env {"HOME" (str home)
                                          "XDG_CONFIG_HOME" (str (fs/path home ".config"))}}
                             "bash" (str (fs/path repo-dir "hooks" "inject-behaviors.sh")))))]
    (try
      (run first-prompt)
      (let [out (run "carry on")]
        (when-not (str/blank? out)
          (get-in (json/parse-string out) ["hookSpecificOutput" "additionalContext"])))
      (finally (fs/delete-tree home)))))

(deftest reminder-parity-test
  (let [home (fs/create-temp-dir)
        ctx (core/context {:repo-dir repo-dir :cwd repo-dir :home (str home)
                           :xdg-config-home (str (fs/path home ".config"))})]
    (try
      (doseq [prompt ["#=spike" "#Spike" "#Frame" "#Code #proceed" "#Design #html #decision-ready"
                      "#=research #Spike" "#deep" "#Spike #nonexistent"]]
        (testing (pr-str prompt)
          (let [active (:leaves (core/expand-tags ctx (core/parse-hashtags prompt)))]
            (is (= (hook-second-turn prompt) (core/reminder-context ctx active))))))
      (finally (fs/delete-tree home)))))

(defn- hook-refusal
  "[exit-code first-stderr-line] of the Claude Code hook for `prompt`, in a fresh HOME."
  [prompt]
  (let [home (fs/create-temp-dir)]
    (try
      (let [{:keys [exit err]} (p/shell {:in (json/generate-string {:prompt prompt :session_id "parity" :cwd repo-dir})
                                         :out :string :err :string :continue true
                                         :extra-env {"HOME" (str home)
                                                     "XDG_CONFIG_HOME" (str (fs/path home ".config"))}}
                                        "bash" (str (fs/path repo-dir "hooks" "inject-behaviors.sh")))]
        [exit (last (str/split-lines err))])
      (finally (fs/delete-tree home)))))

(deftest session-first-turn-parity-test
  (let [home (fs/create-temp-dir)
        ctx (core/context {:repo-dir repo-dir :cwd repo-dir :home (str home)
                           :xdg-config-home (str (fs/path home ".config"))})]
    (try
      (doseq [prompt prompts]
        (testing (pr-str prompt)
          (let [{:keys [inject refuse]} (session/respond ctx [] prompt)]
            (if refuse
              ;; The hook blocks the same prompts: exit 2, its reason on stderr.
              (is (= [2 refuse] (hook-refusal prompt)) "refused as the hook refuses")
              (is (= (session/mark-injection (core-context ctx prompt)) inject)
                  "opencode session command")))))
      (finally (fs/delete-tree home)))))

(defn- hook-turns
  "additionalContext from the Claude Code hook for the last of `prompts`, run in
  order in one session and one fresh HOME."
  [prompts]
  (let [home (fs/create-temp-dir)
        run (fn [prompt]
              (:out (p/shell {:in (json/generate-string {:prompt prompt :session_id "parity" :cwd repo-dir})
                              :out :string :err :string :continue true
                              :extra-env {"HOME" (str home)
                                          "XDG_CONFIG_HOME" (str (fs/path home ".config"))}}
                             "bash" (str (fs/path repo-dir "hooks" "inject-behaviors.sh")))))]
    (try
      (let [out (last (mapv run prompts))]
        (when-not (str/blank? out)
          (get-in (json/parse-string out) ["hookSpecificOutput" "additionalContext"])))
      (finally (fs/delete-tree home)))))

(deftest session-orchestration-turn-parity-test
  (testing "a #: or #> token on a later turn adds its block to the reminder, and leaves the set alone"
    (let [home (fs/create-temp-dir)
          ctx (core/context {:repo-dir repo-dir :cwd repo-dir :home (str home)
                             :xdg-config-home (str (fs/path home ".config"))})]
      (try
        (doseq [[first-prompt later] [["#Spike" "go on #:a:challenge"]
                                      ["#Frame" "go on #>Test>Review*2"]
                                      ["#Frame" "go on #:a:nope"]
                                      ["#Code" "#nonexistent #:a:challenge #::a:diff"]]]
          (testing (pr-str [first-prompt later])
            (let [active (:active (session/respond ctx [] first-prompt))
                  {:keys [inject] new-active :active} (session/respond ctx active later)]
              (is (= (session/mark-injection (hook-turns [first-prompt later])) inject))
              (is (= active new-active)))))
        (finally (fs/delete-tree home))))))

(def ^:private tier-prompts
  ["#:a:Review" "#:a:Review,@cheap #:b:challenge" "#:a:Code #:b:Test #:c:deep,@opus"
   "#:a:challenge,@claude-opus-5-5" "#:a:challenge,@openrouter/~anthropic/claude-opus-latest."
   "#:a:Review,@cheap,@strong #::a:diff,@x" "#:a:deep #::a+b:@x" "#:a:=test,=code"
   "#>Test>Review>Code*" "#>Test,@cheap>r1+r2>Code,@fable #:r1:Review,@strong #:r2:challenge #::r1+r2:diff,@q"
   "#>@strong>Code" "#Code #:a:Review" "#EXPLAIN #>Test>Review" "#:a:challenge"
   "#:a:Code,@claude-opus-5-5" "#>Test,@gpt-5>Review*2"
   ;; on call: its own <spawn>
   "#>Code #:x:deep,@strong" "#>Code #::a+b:diff,@strong #:a:challenge #:b:Review"
   "#:a:challenge #:b:Code #::a:all"])

(defn- tier-home!
  "A fresh HOME whose tiers.json maps strong and cheap for claude-code, strong
  only for eca, with a default of cheap; claude-code's aib-strong agent is
  current, the rest missing."
  []
  (let [home (fs/create-temp-dir)
        tiers (fs/path home ".config" "ai-behaviors" "tiers.json")
        agent (fs/path home ".claude" "agents" "aib-strong.md")]
    (fs/create-dirs (fs/parent tiers))
    (spit (fs/file tiers) (json/generate-string {:tiers ["strong" "cheap"] :default "cheap"
                                                 :hosts {:claude-code {:strong "opus" :cheap "haiku"}
                                                         :eca {:strong "anthropic/claude-opus-5-5"}}}))
    (fs/create-dirs (fs/parent agent))
    (spit (fs/file agent) (str "---\n" core/tier-agent-marker "\nmodel: opus\n---\n"))
    home))

(defn- hook-context-in
  "additionalContext from hook `script` fed `payload`, in `home`."
  [home script payload]
  (let [{:keys [out]} (p/shell {:in (json/generate-string payload)
                                :out :string :err :string :continue true
                                :extra-env {"HOME" (str home)
                                            "XDG_CONFIG_HOME" (str (fs/path home ".config"))}}
                               "bash" (str (fs/path repo-dir "hooks" script)))]
    (when-not (str/blank? out)
      (let [json (json/parse-string out)]
        (or (get-in json ["hookSpecificOutput" "additionalContext"])
            (get json "additionalContext"))))))

(deftest tier-parity-test
  (let [home (tier-home!)
        ctx-for (fn [host] (core/context {:repo-dir repo-dir :cwd repo-dir :home (str home)
                                          :xdg-config-home (str (fs/path home ".config")) :host host}))
        cc (ctx-for "claude-code")
        eca (ctx-for "eca")]
    (try
      ;; one session per prompt: the hooks keep a session's behaviors in HOME
      (doseq [[i prompt] (map-indexed vector tier-prompts)]
        (testing (pr-str prompt)
          (is (= (core-context cc prompt)
                 (hook-context-in home "inject-behaviors.sh" {:prompt prompt :session_id (str "tier" i) :cwd repo-dir}))
              "Claude Code hook")
          (when-not (on-call? eca prompt)
            (is (= (core-context eca prompt)
                   (hook-context-in home "eca-inject-behaviors.sh" {:prompt prompt :chat_id (str "tier" i) :workspaces [repo-dir]}))
                "ECA hook"))))
      (testing "the fixture exercises every kind of spawn line"
        (let [all (str/join "\n" (map #(core-context cc %) tier-prompts))]
          (doseq [s ["subagent type aib-strong" "general full-tool subagent with model opus"
                     "is not a tier, and claude-code takes only" "from default" "from #=review"
                     "Tier agents missing or out of date on claude-code: aib-cheap."
                     "(from #=code; @claude-opus-5-5 is not a tier" "Stage 2 (Review) runs at most 2 times"
                     "When you spawn one below" "- b (a+b): subagent type aib-strong"]]
            (is (str/includes? all s) s)))
        (is (str/includes? (core-context eca "#:a:Review,@cheap") "tier cheap from @cheap is not mapped for eca")))
      (finally (fs/delete-tree home)))))
