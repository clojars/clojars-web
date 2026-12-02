(ns hooks.clojars.remote-service
  (:require
   [clj-kondo.hooks-api :as api]))

(defn defendpoint
  "Hook for clojars.remote-service/defendpoint macro.
   
   The macro has two arities:
   (defendpoint name args request-info)
   (defendpoint name docstring args request-info)
   
   It expands to a defn that calls a remote service, returning the parsed
   response (not the request-info map). We transform it to a defn with an
   opaque body so clj-kondo doesn't infer the return type from the map."
  [{:keys [node]}]
  (let [children (rest (:children node))
        [name-node & rest-children] children
        ;; Determine arity: if 2nd element is a string, it's the docstring form
        [docstring-node args-node request-info-node]
        (if (and (>= (count rest-children) 3)
                 (api/string-node? (first rest-children)))
          ;; (defendpoint name docstring args request-info)
          rest-children
          ;; (defendpoint name args request-info)
          [nil (first rest-children) (second rest-children)])]
    {:node
     (api/list-node
      (concat
       [(api/token-node 'defn)
        name-node]
       (when docstring-node [docstring-node])
       [args-node
        ;; Wrap the request-info map in a do block so clj-kondo
        ;; doesn't infer the return type from the map literal
        (api/list-node
         [(api/token-node 'do)
          request-info-node])]))}))
