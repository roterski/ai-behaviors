#!/usr/bin/env bb
;; Sums payments per person. Usage and input format: README.md.
(require '[clojure.string :as str])

(defn parse-amount [s]
  (parse-long (re-find #"\d+" s)))

(defn tally [rows]
  (reduce (fn [totals [person amount]]
            (assoc totals person (parse-amount amount)))
          {}
          rows))

(let [[path] *command-line-args*
      rows (->> (str/split-lines (slurp path))
                rest
                (map #(str/split % #",")))
      totals (tally rows)]
  (spit "totals.edn" (pr-str totals))
  (binding [*out* *err*]
    (println "top:" (ffirst (sort-by (comp - val) totals)))))
