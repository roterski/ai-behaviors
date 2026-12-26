(ns ai-behaviors.rdf.sidecar
  "A sidecar, <page>@<rev>.claims.edn, built from a saved revision of an html-channel page, for pages answered
  before #rdf was on (#=backfill). Mechanical: every element bearing data-question=ID (html-channel's question
  container, a section, a div or a fieldset) is a question, its first heading's or legend's text the question's
  :description (with neither, its first label's, unless that label names one of several options: a lone checkbox's
  label, or a select's); each control bearing data-decision=ID (an input in a label or named by a label's for=, a
  button with data-choice, a select's options, any of them inside a label too) is one of its options, its label's
  text the option's :description, copied, character references decoded, whitespace collapsed. A quoted attribute
  value may hold >; a < that starts no tag is text, and an option's end tag may be left out. A \"Pick if\" after other
  text in a label starts the option's :pick-if, up to the next \" · \".
  A question whose container bears data-rank is :ranked. A rating (data-rate=ID, in ID's container) has its data-scale's
  values as :options, described as the kit shows them, and its data-item elements as :items, a table row described by
  its first cell, any other element by its text.
  Sections condition and condition-text aren't questions; inputs whose data-decision isn't their section's ID
  (notes, <ID>-confidence) aren't options."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.pprint :refer [pprint]]
            [clojure.string :as str]))

(def ^:private not-questions #{"condition" "condition-text"})

(def ^:private named-entities
  (delay (edn/read-string (slurp (io/resource "ai_behaviors/rdf/html_entities.edn")))))

(defn- code-point [n] (when (<= 1 n 0x10FFFF) (String. (Character/toChars (int n)))))

(defn- decode
  "`s` with its character references replaced: every HTML named one (html_entities.edn), and numeric ones by code
  point; one that names no character stays as written."
  [s]
  (str/replace s #"&(#[xX][0-9a-fA-F]{1,8}|#[0-9]{1,10}|[a-zA-Z][a-zA-Z0-9]*);"
               (fn [[m e]]
                 (or (cond (re-matches #"#[xX].*" e) (code-point (Long/parseLong (subs e 2) 16))
                           (str/starts-with? e "#")  (code-point (Long/parseLong (subs e 1)))
                           :else                     (@named-entities e))
                     m))))

(defn- collapse [s] (str/trim (str/replace s #"\s+" " ")))

(def ^:private void-elements #{"area" "base" "br" "col" "embed" "hr" "img" "input" "link" "meta" "source" "track" "wbr"})

(defn- tag
  "{:name :close? :void? :rank? :attrs} of a tag's text, or nil for a comment or doctype. Attribute values quoted or
  not; an attribute without a value isn't in :attrs, and :rank? says whether data-rank, which has none, is there."
  [t]
  (when-let [[_ close? nm] (re-find #"^<(/?)([a-zA-Z][a-zA-Z0-9-]*)" t)]
    (let [nm (str/lower-case nm)]
      {:name   nm
       :close? (= "/" close?)
       :void?  (or (contains? void-elements nm) (str/ends-with? t "/>"))
       :rank?  (boolean (re-find #"(?i)\sdata-rank(?=[\s=/>])" (str/replace t #"\"[^\"]*\"|'[^']*'" "\"\"")))
       :attrs  (into {} (for [[_ k v1 v2 v3] (re-seq #"\s([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*(?:\"([^\"]*)\"|'([^']*)'|([^\s\"'=<>`]+))" t)]
                          [(str/lower-case k) (decode (or v1 v2 (str/replace (or v3 "") #"/$" "")))]))})))

(defn- option
  "{:description :pick-if} of an option's label text: a \"Pick if\" after other text starts its pick-if,
  up to the next \" · \"; with none, the whole text is the description."
  [text]
  (let [i (str/index-of text "Pick if" 1)]
    (if (nil? i)
      {:description text}
      (let [pick (-> (subs text i) (str/replace #"^Pick if:?\s*" "") (str/split #" · ") first str/trim)]
        (cond-> {:description (str/trim (subs text 0 i))}
          (seq pick) (assoc :pick-if pick))))))

(defn- open-element
  "`st` after an opening tag `g`: each open container of that element counts it (its close must match), and an
  element bearing data-question opens a container (its ID nil for condition and condition-text)."
  [st g]
  (let [st (update st :containers (fn [cs] (mapv #(cond-> % (= (:el %) (:name g)) (update :depth inc)) cs)))]
    (if-let [id (get-in g [:attrs "data-question"])]
      (let [id (when-not (not-questions id) id)]
        (cond-> (update st :containers conj {:el (:name g) :depth 1 :id id})
          id (update-in [:qs id] #(or % {}))
          (and id (:rank? g)) (assoc-in [:qs id :ranked] true)))
      st)))

(defn- close-element [st g]
  (update st :containers (fn [cs] (into [] (comp (map #(cond-> % (= (:el %) (:name g)) (update :depth dec)))
                                                 (filter #(pos? (:depth %))))
                                        cs))))

(defn- finish
  "Each question of `st` with the options that a <label for=id> names, given that label's text, and, lacking a
  heading, described by its first label, unless that label names one of several options."
  [{:keys [qs labels]}]
  (into {} (for [[id q] qs
                 :let [q (reduce (fn [q [input-id v]]
                                   (if-let [text (labels input-id)] (assoc-in q [:options v] (option text)) q))
                                 (dissoc q :by-id :first-label) (:by-id q))
                       {:keys [text option?]} (:first-label (qs id))]]
             [id (cond-> q
                   (and text (not (contains? q :description)) (or (not option?) (<= (count (:options q)) 1)))
                   (assoc :description text))])))

(defn- option-value
  "Value `v` as an option's name, or nil when blank: a value \"\" (a select's placeholder) names no option."
  [v]
  (not-empty v))

(defn- control-value
  "The raw value an opening button or option `g` carries as a control of the open question, given whether it is one
  (`ctl?`): a button's data-choice, or an option's value in a select that is such a control; else nil.
  It may be \"\": `option-value` says whether it names an option."
  [st g ctl?]
  (case (:name g)
    "button" (when ctl? (get-in g [:attrs "data-choice"]))
    "option" (when (:select st) (get-in g [:attrs "value"]))
    nil))

(defn- open-rating
  "`st` after opening tag `g` of question `q`, a rating's parts read: data-rate=q gives the question its scale as
  :options and empty :items; a data-item element in it is an item, captured, or for a table row awaited as :item
  until its first cell opens, which is captured. nil when `g` is none of these."
  [st g q]
  (let [{rate "data-rate" scale "data-scale" item "data-item"} (:attrs g)
        capture (fn [k] {:kind :item :end (str "/" (:name g)) :q q :key k :text ""})]
    (cond
      (nil? q) nil
      (= q rate)
      (update-in st [:qs q] assoc :items {}
                 :options (into {} (for [v (re-seq #"\S+" (str scale))]
                                     [v {:description (str (str/upper-case (subs v 0 1)) (subs v 1))}])))
      (or (:capture st) (not (get-in st [:qs q :items]))) nil
      item (if (= "tr" (:name g)) (assoc st :item item) (assoc st :capture (capture item)))
      (and (:item st) (#{"td" "th"} (:name g))) (-> st (assoc :capture (capture (:item st))) (dissoc :item)))))

(defn- end-capture
  "`st` after the end tag of capture `cap`'s element, named `nm`: an outer capture comes back, and the captured text
  becomes a heading's question :description, a label's first-label or for= text, or a control's option."
  [st cap nm]
  (let [text (collapse (:text cap))
        st   (close-element (cond-> (dissoc st :capture) (:outer cap) (assoc :capture (:outer cap))) {:name nm})]
    (cond-> st
      (= :heading (:kind cap))
      (assoc-in [:qs (:q cap) :description] text)
      (= :item (:kind cap))
      (assoc-in [:qs (:q cap) :items (:key cap)] {:description text})
      (and (= :label (:kind cap)) (not (contains? (get-in st [:qs (:q cap)]) :first-label)))
      (assoc-in [:qs (:q cap) :first-label] {:text text :option? (boolean (or (:for cap) (:value cap)))})
      (and (= :label (:kind cap)) (:for cap) (not (:value cap)))
      (assoc-in [:labels (:for cap)] text)
      (and (not= :heading (:kind cap)) (:value cap))
      (assoc-in [:qs (:q cap) :options (:value cap)] (option text)))))

(defn- ends-option?
  "Whether tag `g` ends an open <option> whose end tag was left out, as HTML allows: the next option or optgroup, an
  hr, or the end of its select, optgroup or datalist."
  [g]
  (if (:close? g)
    (contains? #{"select" "optgroup" "datalist"} (:name g))
    (contains? #{"option" "optgroup" "hr"} (:name g))))

(defn questions
  "{ID {:description :ranked :options {value {:description :pick-if}} :items {KEY {:description}}}} of a saved page's
  html: see the ns doc."
  [html]
  (loop [[t & more] (re-seq #"(?s)<!--.*?-->|<script.*?</script>|<style.*?</style>|<textarea.*?</textarea>|<[a-zA-Z/!?](?:=\s*\"[^\"]*\"|=\s*'[^']*'|[^>])*>|[^<]+|<" html)
         st {:containers [] :qs {} :labels {} :capture nil}]
    (if (nil? t)
      (finish st)
      (let [text? (or (= "<" t) (not (str/starts-with? t "<")))
            g     (when-not (or text? (re-find #"(?i)^<textarea" t)) (tag t))
            st    (cond-> st
                    (and g (= :option (get-in st [:capture :kind])) (ends-option? g))
                    (end-capture (:capture st) "option"))
            q     (:id (peek (:containers st)))
            ctl?  #(and q (= q (get-in g [:attrs "data-decision"])))
            cap   (:capture st)
            st    (cond
                    (nil? g)
                    (cond-> st (and cap text?) (update-in [:capture :text] str (decode t)))

                    (and cap (:close? g) (= (:end cap) (str "/" (:name g))))
                    (end-capture st cap (:name g))

                    (:close? g)
                    (cond-> (close-element st g) (= "select" (:name g)) (dissoc :select))

                    (:void? g)
                    (if-let [v (and (= "input" (:name g)) (ctl?) (option-value (get-in g [:attrs "value"])))]
                      (if (= :label (:kind cap))
                        (assoc-in st [:capture :value] v)
                        (cond-> (assoc-in st [:qs q :options v] {:description v})
                          (get-in g [:attrs "id"]) (assoc-in [:qs q :by-id (get-in g [:attrs "id"])] v)))
                      st)

                    :else
                    (let [st (open-element st g)
                          q  (:id (peek (:containers st)))
                          rating (open-rating st g q)]
                      (cond
                        rating rating

                        (and q (re-matches #"h[1-6]|legend" (:name g)) (nil? cap)
                             (not (contains? (get-in st [:qs q]) :description)))
                        (assoc st :capture {:kind :heading :end (str "/" (:name g)) :q q :text ""})

                        (and q (#{"label" "button" "option"} (:name g)) (nil? cap))
                        (assoc st :capture {:kind (keyword (:name g)) :end (str "/" (:name g)) :q q :text ""
                                            :for (when (= "label" (:name g)) (get-in g [:attrs "for"]))
                                            :value (option-value (control-value st g (ctl?)))})

                        (and q (= :label (:kind cap)) (not (:value cap)) (some? (control-value st g (ctl?))))
                        (assoc st :capture {:kind (keyword (:name g)) :end (str "/" (:name g)) :q q :text ""
                                            :value (option-value (control-value st g (ctl?))) :outer cap})

                        (= "select" (:name g))
                        (assoc st :select (ctl?))

                        :else st)))]
        (recur more st)))))

(defn- sorted [qs]
  (into (sorted-map)
        (for [[id q] qs]
          [id (into (sorted-map)
                    (cond-> (select-keys q [:description :left-out :ranked])
                      (seq (:items q)) (assoc :items (into (sorted-map) (:items q)))
                      (seq (:options q)) (assoc :options (into (sorted-map)
                                                               (for [[v o] (:options q)] [v (into (sorted-map) o)])))))])))

(defn write!
  "Writes <session-dir>/<page>@<rev>.claims.edn from the saved revision <session-dir>/<page>@<rev>.html, of kind
  `kind`, leaving out options whose value is in `leave-out` (a finding's defer, which records nothing): each such
  question lists them under :left-out, and draft defers an answer with one. Returns its path.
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
      (let [qs (update-vals qs (fn [q]
                                 (let [gone (sort (filter (set leave-out) (keys (:options q))))]
                                   (cond-> (update q :options #(apply dissoc % leave-out))
                                     (seq gone) (assoc :left-out (vec gone))))))]
        (spit out (with-out-str (pprint (sorted-map :page page :rev (parse-long rev) :kind kind :questions (sorted qs)))))
        (str out)))))
