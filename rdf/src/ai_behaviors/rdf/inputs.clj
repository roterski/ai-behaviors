(ns ai-behaviors.rdf.inputs
  "What a session's stores are built from (see session/build!): html-channel's answers log,
  <session>/decisions.jsonl, which this tool only reads, and the session's input log, rdf/inputs.jsonl,
  which only it writes: one JSON line per accepted command, numbered from 1, never rewritten:
    {\"n\" 3 \"at\" \"2026-12-16T…Z\" \"cmd\" \"record-page\" \"page\" \"p\" \"by\" \"Ann\" \"model\" \"M\"
     \"done-at\" \"…\" \"file\" \"3-p.additions.edn\"}
  A command's input file is kept as rdf/inputs/<n>-<its name>, also never rewritten."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn log-path [session-dir] (str (io/file session-dir "rdf" "inputs.jsonl")))
(defn answers-path [session-dir] (str (io/file session-dir "decisions.jsonl")))
(defn kept-path
  "Where `input`'s file is kept."
  [session-dir input] (str (io/file session-dir "rdf" "inputs" (:file input))))

(defn- json-lines [path keywords?]
  (if (fs/exists? path)
    (mapv #(json/parse-string % keywords?) (remove str/blank? (fs/read-all-lines (io/file path))))
    []))

(defn read-log
  "The session's inputs, in order: [{:n :at :cmd …}]; [] before the first."
  [session-dir] (json-lines (log-path session-dir) true))

(defn keep-file!
  "Copies `file` to rdf/inputs/<n>-<its name> and returns that name, the input's :file."
  [session-dir n file]
  (let [kept (str n "-" (fs/file-name file))
        to   (io/file session-dir "rdf" "inputs" kept)]
    (io/make-parents to)
    (fs/copy file to {:replace-existing true})
    kept))

(defn append!
  "Appends `input` to the log. Pre: its :n is one past the log's last."
  [session-dir input]
  (spit (log-path session-dir) (str (json/generate-string input) "\n") :append true))

;; ---------------------------------------------------------------- answers

(defn- done-line? [l] (and (= "status" (get l "id")) (= "done" (get l "value"))))

(defn- page-lines [session-dir page]
  (filter #(= page (get % "page")) (json-lines (answers-path session-dir) false)))

(defn last-done
  "When the reader last clicked Done on `page`: the \"at\" of its last status=done line; nil if never."
  [session-dir page]
  (some-> (last (filter done-line? (page-lines session-dir page))) (get "at")))

(defn page-state
  "`page`'s answers as html-channel's decisions give them, as of the Done line at `done-at`:
  {\"done\" true \"decisions\" {id {\"value\" \"rev\" \"at\"}} \"conditions\" [{\"id\" \"value\" \"at\"}]}, the page's lines
  up to and with that one, the last per id; \"conditions\" has every line of condition and condition-text, in order,
  as an answer is recorded with the one set when it was given. A line after it, answered without a Done since, isn't read (#html: nothing before Done).
  Throws when the log has no such Done line: the input names a Done the answers log lacks."
  [session-dir page done-at]
  (let [[before [done]] (split-with #(not (and (done-line? %) (= done-at (get % "at")))) (page-lines session-dir page))]
    (when-not done
      (throw (ex-info (str (answers-path session-dir) " has no Done on " page " at " done-at) {:page page :done-at done-at})))
    {"done"      true
     "conditions" (into [] (comp (filter #(#{"condition" "condition-text"} (get % "id"))) (map #(select-keys % ["id" "value" "at"]))) before)
     "decisions" (reduce (fn [m l] (assoc m (get l "id") (select-keys l ["value" "rev" "at"]))) {} (concat before [done]))}))
