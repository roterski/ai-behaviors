(ns ai-behaviors.api-test
  (:require [ai-behaviors.api :as api]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest catalog-of-this-repo
  (let [by-name (into {} (map (juxt :name identity)) (api/catalog))
        research (by-name "Research")]
    (is (= :composites (:group research)))
    (is (= "#=research" (:mode research)))
    (is (str/starts-with? (:summary research) "Investigate"))
    (is (= :modes (:group (by-name "=research"))))
    (is (= :modifiers (:group (by-name "html"))))
    (is (every? :mode (filter #(= :composites (:group %)) (vals by-name)))
        "every shipped composite holds a mode")))
