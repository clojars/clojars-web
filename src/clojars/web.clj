(ns clojars.web
  (:require
   [cemerick.friend :as friend]
   [cemerick.friend.workflows :as workflows]
   [cheshire.core :as json]
   [clojars.auth :as auth :refer [try-account]]
   [clojars.config :refer [config]]
   [clojars.errors :refer [wrap-exceptions]]
   [clojars.friend.oauth.github :as github]
   [clojars.friend.oauth.gitlab :as gitlab]
   [clojars.friend.registration :as registration]
   [clojars.http-utils :refer [wrap-secure-session wrap-additional-security-headers]]
   [clojars.log :as log]
   [clojars.middleware :refer [wrap-ignore-trailing-slash]]
   [clojars.routes.api :as api]
   [clojars.routes.artifact :as artifact]
   [clojars.routes.group :as group]
   [clojars.routes.repo :as repo]
   [clojars.routes.session :as session]
   [clojars.routes.token :as token]
   [clojars.routes.token-breach :as token-breach]
   [clojars.routes.user :as user]
   [clojars.routes.verify :as verify]
   [clojars.web.browse :refer [browse]]
   [clojars.web.common :as common :refer [html-doc]]
   [clojars.web.dashboard :refer [dashboard index-page]]
   [clojars.web.search :as search]
   [clojure.java.io :as io]
   [co.deps.ring-etag-middleware :refer [wrap-file-etag]]
   [compojure.core :refer [ANY context GET PUT routes]]
   [compojure.route :refer [not-found]]
   [hiccup2.core :as h]
   [malli.core :as m]
   [ring.middleware.content-type :refer [wrap-content-type]]
   [ring.middleware.defaults :as ring-defaults]
   [ring.middleware.flash :refer [wrap-flash]]
   [ring.middleware.not-modified :refer [wrap-not-modified]]
   [ring.middleware.session-timeout :refer [wrap-idle-session-timeout]]
   [ring.util.response :refer [bad-request content-type redirect]]))

(let [throw* #(throw (ex-info
                      "page must be an positive integer"
                      {:report? false
                       :title "Bad Request"
                       :error-message "The page query parameter must be a positive integer."
                       :status 400}))]
  (defn- try-parse-page
    "Will throw a targeted error if maybe-page doesn't parse as a positive integer."
    [maybe-page]
    (when maybe-page
      (let [page (try
                   (Integer/parseInt maybe-page)
                   (catch Exception _
                     (throw*)))]
        (when (<= page 0)
          (throw*))
        page))))

(defn- main-routes
  [{:as _system :keys [db email-validation event-emitter hcaptcha hibp mailer search stats]}]
  (let [db (:spec db)]
    (routes
     (GET "/" {:keys [flash]}
          (try-account
           #(if %
              (dashboard db % flash)
              (index-page db stats %))))
     (GET "/search" {:keys [params]}
          (try-account
           #(let [validated-params (-> params
                                       (update :page try-parse-page))]
              (search/search search % validated-params))))
     (GET "/projects" {:keys [params]}
          (try-account
           #(let [validated-params
                  (-> params
                      (update :from (partial common/check-no-null-bytes "from"))
                      (update :page try-parse-page))]
              (browse db % validated-params))))
     (GET "/security" []
          (try-account
           #(html-doc "Security" {:account %}
                      (h/raw (slurp (io/resource "security.html"))))))
     (GET "/dmca" []
          (try-account
           #(html-doc "DMCA" {:account %}
                      (h/raw (slurp (io/resource "dmca.html"))))))
     (session/routes db event-emitter)
     (group/routes db event-emitter)
     (artifact/routes db stats)
     ;; user routes must go after artifact routes
     ;; since they both catch /:identifier
     (user/routes db email-validation event-emitter hcaptcha hibp mailer)
     (verify/routes db event-emitter)
     (token/routes db event-emitter)
     (api/routes db stats)
     (PUT "*" _ {:status 405 :headers {} :body "Did you mean to use /repo?"})
     (ANY "*" _
          (try-account
           #(not-found
             (html-doc "Page not found" {:account %}
                       [:div.small-section
                        [:h1 "Page not found"]
                        [:p "Thundering typhoons!  I think we lost it.  Sorry!"]])))))))

(def ^:private defaults-config
  (-> ring-defaults/secure-site-defaults
      ;; Be more strict than the default; we never want to be frame-embedded
      (assoc-in [:security :frame-options] :deny)
      ;; we handle this in nginx
      (update :security dissoc :ssl-redirect)
      ;; We have our own session impl in http-utils
      (dissoc :session)))

(def ^:private params-schema
  "The schema for params for all routes other than /repo or /token-breach. We
  currently only expect params to be strings, so this prevents vector (a[]=b) or
  map (a[b]=c) params from coming through and triggering exceptions for code
  that expects strings.

  We typically only see vector or map params when someone is attempting to fuzz
  the API.

  This schema will need to be expanded if we ever to need to use vector or map
  params."
  ;; We allow string keys here, as the keyword-params middleware does not
  ;; convert strings that start with a number to keywords, leaving them as strings. We see
  ;; keys like this on .svg routes as an attempt to cache-bust (ex: `?1234`)
  [:map-of [:or :keyword :string] :string])

(defn wrap-reject-invalid-params
  "Checks `:params` from the request against `params-schema`, returning a 400 if
  validation fails. This should be within `wrap-params`, so query + form params
  are merged to `:params`."
  [f]
  (fn [{:as req :keys [params]}]
    (if (m/validate params-schema params)
      (f req)
      (let [explanation (pr-str (m/explain params-schema params))]
        (log/warn {:tag         :invalid-params
                   :explanation explanation})
        (-> {:explanation explanation}
            (json/encode)
            (bad-request)
            (content-type "application/json"))))))

(def session-timeout-seconds
  ;; 1 day
  86400)

(defn clojars-app
  [{:as system
    :keys [db
           email-validation
           error-reporter
           event-emitter
           hcaptcha
           hibp
           http-client
           github
           gitlab
           search
           storage]}]
  (let [db (:spec db)]
    (routes
     (-> (context
          "/repo" _
          (-> (repo/routes storage db event-emitter search)
              (friend/authenticate
               {:credential-fn (auth/token-credential-fn db)
                :workflows [(workflows/http-basic :realm "clojars")]
                :allow-anon? false
                :unauthenticated-handler
                (partial workflows/http-basic-deny "clojars")})
              (repo/wrap-reject-non-token db)
              (repo/wrap-exceptions error-reporter)
              (repo/wrap-file (:repo (config)))
              (log/wrap-request-context)
              (repo/wrap-reject-double-dot)))
         ;; We need to time the repo sessions out so they can be cleared from
         ;; the db, but users would never hit this in practice, as clients don't
         ;; reuse sessions, and an upload session would have to pause for over
         ;; 24 hours for this to trigger
         (wrap-idle-session-timeout {:timeout session-timeout-seconds
                                     :timeout-response {:status 400
                                                        :body "Session timed out"}})
         (wrap-secure-session db))
     (-> (token-breach/routes db event-emitter)
         (wrap-exceptions error-reporter)
         (log/wrap-request-context))
     (-> (main-routes system)
         ;; Must be inside friend/authenticate, it needs the current identity
         (auth/wrap-require-verified-email db)
         (friend/authenticate
          {:workflows [(auth/interactive-form-with-mfa-workflow db event-emitter hibp)
                       (registration/workflow db hcaptcha email-validation hibp event-emitter)
                       (github/workflow github http-client db event-emitter)
                       (gitlab/workflow gitlab http-client db event-emitter)]})
         (wrap-reject-invalid-params)
         (wrap-exceptions error-reporter)
         (log/wrap-request-context)
         ;; Use flash directly since we have custom session logic, so can't use
         ;; ring-defaults' session support
         (wrap-flash)
         (ring-defaults/wrap-defaults defaults-config)
         (wrap-additional-security-headers)
         (wrap-idle-session-timeout {:timeout session-timeout-seconds
                                     :timeout-response (redirect "/login")})
         (wrap-secure-session db)
         (wrap-content-type)
         (wrap-file-etag)
         (wrap-not-modified)
         (wrap-ignore-trailing-slash)))))
