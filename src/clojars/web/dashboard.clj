(ns clojars.web.dashboard
  (:require
   [clojars.models.group-verification :as group-verification-m]
   [clojars.models.jar :as jar-m]
   [clojars.models.permission :as permission-m]
   [clojars.stats :as stats]
   [clojars.web.common :refer [audit-table flash html-doc html-doc-with-large-header
                               jar-link group-link tag
                               verified-group-badge verified-group-badge-small]]
   [clojars.web.structured-data :as structured-data]
   [hiccup.element :refer [unordered-list link-to]]))

(def recent-jars-cache
  (atom nil))

(defn recent-jars
  "Caches recent jars in memory under the max jar id, and uses that
  cached value until a new jar is added."
  [db]
  (let [max-id (jar-m/max-jars-id db)]
    (if-let [jars (get @recent-jars-cache max-id)]
      jars
      (let [jars (jar-m/recent-jars db)]
        (reset! recent-jars-cache {max-id jars})
        jars))))

(defn recent-jar [stats jar-map]
  (let [description (:description jar-map)
        truncate-length 120]
    [:li.col-xs-12.col-sm-6.col-md-4
     [:div.recent-jar
      [:div.recent-jar-title
       [:h3 (jar-link jar-map)]
       (when (:verified-group? jar-map)
         verified-group-badge)]
      [:p.recent-jar-description
       (if (> (count description) truncate-length)
         (str (subs description 0 truncate-length) "...")
         description)]
      [:p.hint.total-downloads "Downloads: " (-> (stats/download-count stats
                                                                       (:group_name jar-map)
                                                                       (:jar_name jar-map))
                                                 (stats/format-stats))]]]))

(defn index-page [db stats account]
  (html-doc-with-large-header
   nil
   {:account account
    :description "Clojars is an easy to use community repository for open source Clojure libraries."}
   structured-data/website
   structured-data/organisation
   [:article.row
    [:div.push-information.col-xs-12.col-sm-4
     [:h3.push-header "Deploy with "
      (link-to "http://leiningen.org/" "Leiningen")]
     [:div#leiningen.push-example.select-text
      [:pre.push-example-leiningen
       (tag "$") " lein deploy clojars\n"]]]
    [:div.push-information.col-xs-12.col-sm-4
     [:h3.push-header "Deploy with "
      (link-to "https://clojure.org/guides/deps_and_cli" "Clojure CLI")
      " (using "
      (link-to "https://github.com/slipset/deps-deploy" "deps-deploy")
      ")"]
     [:div#clojure-cli.push-example.select-text
      [:pre.push-example-clojure-cli
       (tag "$") " clojure -X:deps mvn-pom\n"
       (tag "$") " clojure -X:deploy\n"]]]
    [:div.push-information.col-xs-12.col-sm-4
     [:h3.push-header "Maven Repository (running a " [:a {:href "https://github.com/clojars/clojars-web/wiki/Mirrors"} "mirror"] "?)"]
     [:div#maven.push-example.select-text
      [:pre
       (tag "<repository>\n")
       (tag "  <id>") "clojars.org" (tag "</id>\n")
       (tag "  <url>") "https://repo.clojars.org" (tag "</url>\n")
       (tag "</repository>")]]]]
   [:div.recent-jars-header-container.row
    [:h2.recent-jars-header.col-xs-12
     "Recently pushed projects"]]
   [:ul.recent-jars-list.row (map #(recent-jar stats %) (recent-jars db))]))

(defn dashboard
  [db account flash-msg]
  (let [heading (format "Dashboard (%s)" account)]
    (html-doc
     heading
     {:account account}
     [:div.light-article.col-xs-12
      [:h1 heading]
      (flash flash-msg)
      [:div.col-xs-12.col-sm-4
       [:div.dash-palette
        [:h2 "Your Projects"]
        (let [jars (jar-m/jars-by-username db account)]
          (if (seq jars)
            (unordered-list (map jar-link jars))
            [:p "You don't have any projects, would you like to "
             (link-to "https://github.com/clojars/clojars-web/wiki/Pushing" "add one")
             "?"]))]]
      [:div.col-xs-12.col-sm-4
       [:div.dash-palette
        [:h2 "Your Groups"]
        (unordered-list
         (map (fn [group-name]
                (let [verified-group? (group-verification-m/find-group-verification db group-name)]
                  (list [:span (group-link group-name)]
                        (when verified-group?
                          verified-group-badge-small))))
              (permission-m/find-groupnames db account)))]]
      [:div.col-xs-12.col-sm-4
       [:div.dash-palette
        [:h2 "FAQ"]
        [:ul
         [:li (link-to "https://github.com/clojars/clojars-web/wiki/Tutorial" "How I create a new project?")]
         [:li (link-to "https://github.com/clojars/clojars-web/wiki/Pushing" "How do I deploy to clojars?")]
         [:li (link-to "https://github.com/clojars/clojars-web/wiki/Data" "How can I access clojars data programmatically?")]
         [:li (link-to "https://github.com/clojars/clojars-web/wiki/Groups" "What are groups?")]
         [:li (link-to "https://github.com/clojars/clojars-web/wiki/Verified-Group-Names" "How do I verify a group name?")]
         [:li (link-to "https://github.com/clojars/clojars-web/wiki/" "More...")]]]]]
     (audit-table db account {:username account}))))
