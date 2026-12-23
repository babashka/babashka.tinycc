(ns hooks.babashka.tinycc
  (:require [clj-kondo.hooks-api :as api]))

(defn compiled-defn
  "Rewrites babashka.tinycc/defn to clojure.core/defn with the arity of argtypes."
  [{:keys [node]}]
  (let [[name & args] (rest (:children node))
        [prefix [argtypes & others]] (split-with (some-fn api/string-node? api/map-node?) args)
        [fixed variadic] (when (api/vector-node? argtypes)
                           (split-with #(not= :& (api/sexpr %)) (:children argtypes)))
        params (cond-> (mapv #(api/token-node (symbol (str "_arg" %))) (range (count fixed)))
                 (or (seq variadic) (not (api/vector-node? argtypes)))
                 (conj (api/token-node '&) (api/token-node '_args)))]
    {:node (api/list-node
            (list (api/token-node 'do)
                  (api/vector-node (cons argtypes others))
                  (api/list-node
                   (concat [(api/token-node 'clojure.core/defn) name]
                           prefix
                           [(api/vector-node params)
                            (api/list-node [(api/token-node 'clojure.core/deref)
                                            (api/list-node [(api/token-node 'clojure.core/atom)
                                                            (api/token-node nil)])])]))))}))
