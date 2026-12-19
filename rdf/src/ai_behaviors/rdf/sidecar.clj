(ns ai-behaviors.rdf.sidecar
  "A sidecar, <page>@<rev>.claims.edn, built from a saved revision of an html-channel page, for pages answered
  before #rdf was on (#=backfill). Mechanical: every <section data-question=ID> is a question, its first heading's
  text the question's :description (with no heading, its first label's: a lone checkbox's); each control bearing data-decision=ID (an input in a label, a button with
  data-choice, a select's options) is one of its options, its label's text the option's :description, copied,
  whitespace collapsed. A label's text from \"Pick if\" on is the option's :pick-if, up to the next \" · \".
  Sections condition and condition-text aren't questions; inputs whose data-decision isn't their section's ID
  (notes, <ID>-confidence) aren't options."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]))

(def ^:private not-questions #{"condition" "condition-text"})

(def ^:private entities {"amp" "&" "lt" "<" "gt" ">" "quot" "\"" "apos" "'" "#39" "'" "nbsp" " "})

(defn- decode [s]
  (str/replace s #"&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);"
               (fn [[m e]]
                 (cond (entities e)                 (entities e)
                       (str/starts-with? e "#x")    (str (char (Long/parseLong (subs e 2) 16)))
                       (re-matches #"#[0-9]+" e)    (str (char (Long/parseLong (subs e 1))))
                       :else                        m))))

(defn- collapse [s] (str/trim (str/replace s #"\s+" " ")))

(defn- tag
  "{:name :close? :attrs} of a tag's text, or nil for a comment or doctype."
  [t]
  (when-let [[_ close? nm] (re-find #"^<(/?)([a-zA-Z][a-zA-Z0-9]*)" t)]
    {:name   (str/lower-case nm)
     :close? (= "/" close?)
     :attrs  (into {} (for [[_ k v1 v2] (re-seq #"([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*(?:\"([^\"]*)\"|'([^']*)')" t)]
                        [(str/lower-case k) (decode (or v1 v2))]))}))

(defn- option [text]
  (let [i (str/index-of text "Pick if")]
    (if (nil? i)
      {:description text}
      (let [pick (-> (subs text i) (str/replace #"^Pick if:?\s*" "") (str/split #" · ") first str/trim)]
        (cond-> {:description (str/trim (subs text 0 i))}
          (seq pick) (assoc :pick-if pick))))))

(defn questions
  "{ID {:description :options {value {:description :pick-if}}}} of a saved page's html: see the ns doc."
  [html]
  (loop [[t & more] (re-seq #"(?s)<!--.*?-->|<script.*?</script>|<style.*?</style>|<[^>]+>|[^<]+" html)
         st {:sections [] :qs {} :capture nil}]
    (if (nil? t)
      (:qs st)
      (let [g     (when (str/starts-with? t "<") (tag t))
            q     (some identity (rseq (:sections st)))
            ctl?  #(and q (= q (get-in g [:attrs "data-decision"])))
            cap   (:capture st)
            st    (cond
                    (nil? g)
                    (cond-> st (and cap (not (str/starts-with? t "<"))) (update-in [:capture :text] str (decode t)))

                    (and (= "section" (:name g)) (not (:close? g)))
                    (let [id (get-in g [:attrs "data-question"])
                          id (when-not (not-questions id) id)]
                      (cond-> (update st :sections conj id)
                        id (update-in [:qs id] #(or % {}))))

                    (and (= "section" (:name g)) (:close? g))
                    (update st :sections #(if (seq %) (pop %) %))

                    (and q (re-matches #"h[1-6]" (:name g)) (not (:close? g)) (nil? cap)
                         (not (contains? (get-in st [:qs q]) :description)))
                    (assoc st :capture {:kind :heading :end (str "/" (:name g)) :q q :text ""})

                    (and q (#{"label" "button" "option"} (:name g)) (not (:close? g)) (nil? cap))
                    (assoc st :capture {:kind (keyword (:name g)) :end (str "/" (:name g)) :q q :text ""
                                        :value (case (:name g)
                                                 "button" (when (ctl?) (get-in g [:attrs "data-choice"]))
                                                 "option" (when (:select st) (get-in g [:attrs "value"]))
                                                 nil)})

                    (and (= "select" (:name g)) (not (:close? g)))
                    (assoc st :select (ctl?))

                    (and (= "select" (:name g)) (:close? g))
                    (dissoc st :select)

                    (and (= "input" (:name g)) (ctl?) (get-in g [:attrs "value"]))
                    (if (= :label (:kind cap))
                      (assoc-in st [:capture :value] (get-in g [:attrs "value"]))
                      (assoc-in st [:qs q :options (get-in g [:attrs "value"])] {:description (get-in g [:attrs "value"])}))

                    (and cap (:close? g) (= (:end cap) (str "/" (:name g))))
                    (let [text (collapse (:text cap))]
                      (cond-> (dissoc st :capture)
                        (= :heading (:kind cap))
                        (assoc-in [:qs (:q cap) :description] text)
                        (and (= :label (:kind cap)) (not (contains? (get-in st [:qs (:q cap)]) :first-label)))
                        (assoc-in [:qs (:q cap) :first-label] text)
                        (and (not= :heading (:kind cap)) (:value cap))
                        (assoc-in [:qs (:q cap) :options (:value cap)] (option text))))

                    :else st)]
        (recur more st)))))

(defn- sorted [qs]
  (into (sorted-map)
        (for [[id q] qs
              :let [q (cond-> q (and (not (:description q)) (:first-label q)) (assoc :description (:first-label q)))]]
          [id (into (sorted-map)
                    (cond-> (select-keys q [:description])
                      (seq (:options q)) (assoc :options (into (sorted-map)
                                                               (for [[v o] (:options q)] [v (into (sorted-map) o)])))))])))

(defn write!
  "Writes <session-dir>/<page>@<rev>.claims.edn from the saved revision <session-dir>/<page>@<rev>.html, of kind
  `kind`, leaving out options whose value is in `leave-out` (a finding's defer, which records nothing). Returns its path.
  Pure in the revision: the same file gives the same bytes. Throws, writing nothing, when `page-rev` isn't
  <page>@<rev>, the revision isn't saved, its sidecar exists (a sidecar is never rewritten), or it has no
  data-question section (an older page: the LLM reads it instead)."
  [session-dir page-rev kind leave-out]
  (let [[_ page rev] (or (re-matches #"([a-z0-9-]+)@([0-9]+)" (str page-rev))
                         (throw (ex-info (str page-rev ": not <page>@<rev>") {:page-rev page-rev})))
        html (io/file session-dir (str page-rev ".html"))
        out  (io/file session-dir (str page-rev ".claims.edn"))]
    (when-not (fs/exists? html) (throw (ex-info (str "No saved revision " html) {:file (str html)})))
    (when (fs/exists? out) (throw (ex-info (str out " exists: a sidecar is never rewritten") {:file (str out)})))
    (let [qs (questions (slurp html))]
      (when (empty? qs)
        (throw (ex-info (str html " has no data-question section: an older page, for the LLM to read") {:file (str html)})))
      (let [qs (update-vals qs #(update % :options (fn [os] (apply dissoc os leave-out))))]
        (spit out (with-out-str (pprint (sorted-map :page page :rev (parse-long rev) :kind kind :questions (sorted qs)))))
        (str out)))))
