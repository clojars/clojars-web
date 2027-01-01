(ns clojars.integration.sessions-test
  (:require
   [clojars.auth :as auth]
   [clojars.db :as db]
   [clojars.email :as email]
   [clojars.integration.steps :refer [create-deploy-token enable-mfa login-as
                                      login-as-with-otp+retry register-as
                                      register-unverified-as]]
   [clojars.models.user :as user-m]
   [clojars.test-helper :as help]
   [clojars.time :as time]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [kerodon.core :refer [follow follow-redirect press session visit within]]
   [kerodon.test :refer [has missing? status? text?]]
   [net.cgrand.enlive-html :as enlive]
   [next.jdbc.sql :as sql]
   [one-time.core :as ot])
  (:import
   (java.sql
    Timestamp)
   (java.util
    Date)))

(use-fixtures :each
  help/default-fixture
  help/with-clean-database
  help/run-test-app)

(deftest user-cant-login-with-bad-user-pass-combo
  (-> (session (help/app))
      (login-as "fixture@example.org" "password1234")
      (follow-redirect)
      (has (status? 200))
      (within [:div :p.error]
        (has (text? "Incorrect username or password.Make sure that you are using your username, and not your email to log in.")))))

(deftest user-can-login-and-logout
  (let [app (help/app)]
    (-> (session app)
        (register-as "fixture" "fixture@example.org" "password1234"))
    (doseq [login ["fixture"]]
      (-> (session app)
          (login-as login "password1234")
          (follow-redirect)
          (has (status? 200))
          (within [:.light-article :> :h1]
            (has (text? "Dashboard (fixture)")))
          (follow "logout")
          (follow-redirect)
          (has (status? 200))
          (within [:nav [:li enlive/first-child] :a]
            (has (text? "login")))))))

(deftest user-cant-login-with-deploy-token
  (let [app (help/app)
        _ (-> (session app)
              (register-as "fixture" "fixture@example.org" "password1234"))
        token (create-deploy-token (session app) "fixture" "password1234" "testing")]
    (-> (session app)
        (login-as "fixture" token)
        (follow-redirect)
        (has (status? 200))
        (within [:div :p.error]
          (has (text? "Incorrect username or password."))))))

(deftest user-with-password-wipe-gets-message
  (let [app (help/app)]
    (-> (session app)
        (register-as "fixture" "fixture@example.org" "password1234"))
    (sql/update! help/*db* :users {:password ""} {db/user-column "fixture"})
    (let [state (-> (session app)
                    (login-as "fixture" "password1234")
                    (follow-redirect))]
      (is (= "/forgot-password" (get-in state [:request :uri])))
      (is (str/includes? (apply str (enlive/texts (:enlive state)))
                         auth/password-disabled-message)))))

(deftest login-with-mfa
  (let [app (help/app)]
    (-> (session app)
        (register-as "fixture" "fixture@example.org" "password1234"))
    (let [[otp-secret recovery-code] (enable-mfa (session app) "fixture" "password1234")]
      (testing "with valid token"
        (-> (session app)
            (login-as-with-otp+retry "fixture" "password1234" otp-secret)
            (follow-redirect)
            (has (status? 200))
            (within [:.light-article :> :h1]
              (has (text? "Dashboard (fixture)")))))
      (testing "with a token that is too old"
        (let [the-past (Date. (- (System/currentTimeMillis) 31000))]
          (-> (session app)
              (login-as "fixture" "password1234" (ot/get-totp-token otp-secret {:date the-past}))
              (follow-redirect)
              (has (status? 200))
              (within [:p.error]
                (has (text? "Incorrect two-factor code."))))))
      (testing "with a token that is in the future"
        (let [the-future (Date. (+ (System/currentTimeMillis) 31000))]
          (-> (session app)
              (login-as "fixture" "password1234" (ot/get-totp-token otp-secret {:date the-future}))
              (follow-redirect)
              (has (status? 200))
              (within [:p.error]
                (has (text? "Incorrect two-factor code."))))))
      (testing "with invalid token"
        (-> (session app)
            (login-as "fixture" "password1234" "1")
            (follow-redirect)
            (has (status? 200))
            (within [:p.error]
              (has (text? "Incorrect two-factor code.")))))
      (testing "with recovery code"
        (-> (session app)
            (login-as "fixture" "password1234" recovery-code)
            (follow-redirect)
            (has (status? 200))
            (within [:.light-article :> :h1]
              (has (text? "Dashboard (fixture)"))))
        ;; mfa is now disabled, so login w/o an otp works
        (-> (session app)
            (login-as "fixture" "password1234")
            (follow-redirect)
            (has (status? 200))
            (within [:.light-article :> :h1]
              (has (text? "Dashboard (fixture)"))))))))

;; ---- Email Verification Tests ----

(deftest email-verification-link-verifies-and-redirects-to-login
  ;; Clicking the verification link marks the email verified and redirects to login.
  (let [app (help/app)]
    (user-m/add-user help/*db* "unverified@example.org" "unverified" "password1234")
    (email/expect-mock-emails 1)
    (login-as (session app) "unverified" "password1234")
    (is (true? (email/wait-for-mock-emails)))
    (let [[_ _ body] (first @email/mock-emails)
          [_ code] (re-find #"/email-verification/([a-f0-9]+)" body)]
      (is (string? code))
      (-> (session app)
          (visit (str "/email-verification/" code))
          (follow-redirect)
          (has (status? 200))
          (within [:div.small-section :> :h1]
            (has (text? "Login")))
          (within [:div#notice]
            (has (text? "Your email address has been confirmed. Please log in."))))
      (is (true? (:email_verified (user-m/find-user help/*db* "unverified")))))))

(defn- latest-short-code []
  (let [[_ _ body] (last @email/mock-emails)]
    (second (re-find #"Your verification code is:\s+(\d{6})" body))))

(deftest email-verification-short-code-verifies-and-logs-in
  ;; Entering the short code marks the email verified and completes the login.
  (let [app (help/app)]
    (email/expect-mock-emails 1)
    (let [state (-> (register-unverified-as (session app) "unverified" "unverified@example.org" "password1234")
                    (follow-redirect)
                    (has (status? 200)))]
      (is (true? (email/wait-for-mock-emails)))
      (let [short-code (latest-short-code)]
        (is (string? short-code))
        (is (= 6 (count short-code)))
        (-> state
            (kerodon.core/fill-in "Verification Code" short-code)
            (press "Verify")
            (follow-redirect)
            (has (status? 200))
            (within [:.light-article :> :h1]
              (has (text? "Dashboard (unverified)")))
            (within [:div#notice]
              (has (text? "Your email address has been verified.")))
            ;; the flash is shown once
            (visit "/")
            (within [:.light-article :> :h1]
              (has (text? "Dashboard (unverified)")))
            (has (missing? [:div#notice])))
        (is (true? (:email_verified (user-m/find-user help/*db* "unverified"))))))))

(deftest email-verification-short-code-invalid-shows-error
  ;; Entering an invalid short code shows an error.
  (let [app (help/app)]
    (email/expect-mock-emails 1)
    (-> (register-unverified-as (session app) "unverified" "unverified@example.org" "password1234")
        (follow-redirect)
        (has (status? 200))
        (kerodon.core/fill-in "Verification Code" "000000")
        (press "Verify")
        (follow-redirect)
        (has (status? 200))
        (within [:div#notice]
          (has (text? "Invalid or expired code. Please try again."))))
    (is (false? (:email_verified (user-m/find-user help/*db* "unverified"))))))

(deftest expired-verification-link-shows-error-page
  ;; An invalid or expired link shows the error page.
  (let [app (help/app)]
    (-> (session app)
        (visit "/email-verification/this-code-does-not-exist")
        (has (status? 200))
        (within [:div.small-section :> :h1]
          (has (text? "Verification link expired"))))))

(deftest resend-verification-email
  ;; The resend button sends a fresh verification email.
  (let [app (help/app)]
    (email/expect-mock-emails 1)
    (let [state (-> (register-unverified-as (session app) "unverified" "unverified@example.org" "password1234")
                    (follow-redirect))
          now (time/now)]
      (is (true? (email/wait-for-mock-emails)))
      (email/expect-mock-emails 1)
      ;; We have to move time forward allow a resend after the initial send at
      ;; registration time
      (with-redefs [time/now (constantly (time/seconds-from now 90))]
        (-> state
            (press "Resend verification email")
            (follow-redirect)
            (within [:div#notice]
              (has (text? "Email resent. Please wait 60 seconds before requesting another email."))))
        (is (true? (email/wait-for-mock-emails))))
      (let [[to subject] (first @email/mock-emails)]
        (is (= "unverified@example.org" to))
        (is (= "Confirm your Clojars email address" subject))))))

(deftest registration-redirects-to-email-verification-pending-page
  ;; After registration, the user is sent to the email verification pending page.
  (let [app (help/app)]
    (email/expect-mock-emails 1)
    (-> (session app)
        (register-unverified-as "newuser" "newuser@example.org" "password1234")
        (follow-redirect)
        (has (status? 200))
        (within [:div.small-section :> :h1]
          (has (text? "Please verify your email address."))))
    (is (true? (email/wait-for-mock-emails)))
    (let [[to subject] (first @email/mock-emails)]
      (is (= "newuser@example.org" to))
      (is (= "Confirm your Clojars email address" subject)))))

(deftest post-registration-access-before-verification-redirects-to-login
  (let [app (help/app)]
    (-> (session app)
        (register-unverified-as "newuser" "newuser@example.org" "password1234")
        (follow-redirect)
        (has (status? 200))
        (visit "/mfa")
        (follow-redirect)
        (has (status? 200))
        (within [:div.small-section :> :h1]
          (has (text? "Login"))))))

(deftest post-registration-login-before-verification-redirects-to-verification-page
  (let [app (help/app)
        state (-> (session app)
                  (register-unverified-as "newuser" "newuser@example.org" "password1234")
                  (follow-redirect)
                  (has (status? 200)))
        now (time/now)]
    (email/expect-mock-emails 1)
    ;; We have to move time forward allow a resend after the initial send at
    ;; registration time
    (with-redefs [time/now (constantly (time/seconds-from now 100))]
      (-> state
          (login-as "newuser" "password1234")
          (follow-redirect)
          (has (status? 200))
          (within [:div.small-section :> :h1]
            (has (text? "Please verify your email address."))))
      (is (true? (email/wait-for-mock-emails))))
    (let [[to subject] (first @email/mock-emails)]
      (is (= "newuser@example.org" to))
      (is (= "Confirm your Clojars email address" subject)))))

(deftest old-unverified-account-must-verify-at-login
  ;; Accounts created before the old boundary date are no longer exempt.
  (let [app (help/app)
        pre-boundary-date #inst "2026-10-01"]
    (with-redefs [db/get-time (constantly (Timestamp. (.getTime pre-boundary-date)))]
      (user-m/add-user help/*db* "old@example.org" "olduser" "password1234"))
    (email/expect-mock-emails 1)
    (let [state (-> (session app)
                    (login-as "olduser" "password1234")
                    (follow-redirect)
                    (has (status? 200))
                    (within [:div.small-section :> :h1]
                      (has (text? "Please verify your email address."))))]
      (is (true? (email/wait-for-mock-emails)))
      ;; exactly one verification email is sent
      (is (= 1 (count @email/mock-emails)))
      (-> state
          (kerodon.core/fill-in "Verification Code" (latest-short-code))
          (press "Verify")
          (follow-redirect)
          (has (status? 200))
          (within [:.light-article :> :h1]
            (has (text? "Dashboard (olduser)"))))
      (is (true? (:email_verified (user-m/find-user help/*db* "olduser")))))))

(deftest unverified-account-with-mfa-verifies-after-mfa
  (let [app (help/app)]
    (user-m/add-user help/*db* "mfa@example.org" "mfauser" "password1234")
    (user-m/set-otp-secret-key! help/*db* "mfauser")
    (user-m/enable-otp! help/*db* "mfauser")
    (let [otp-secret (:otp_secret_key (user-m/find-user help/*db* "mfauser"))]
      (email/expect-mock-emails 1)
      (let [state (-> (session app)
                      (login-as-with-otp+retry "mfauser" "password1234" otp-secret)
                      (follow-redirect)
                      (has (status? 200))
                      (within [:div.small-section :> :h1]
                        (has (text? "Please verify your email address."))))]
        (is (true? (email/wait-for-mock-emails)))
        (-> state
            (kerodon.core/fill-in "Verification Code" (latest-short-code))
            (press "Verify")
            (follow-redirect)
            (within [:.light-article :> :h1]
              (has (text? "Dashboard (mfauser)"))))))))

(deftest email-verification-locks-out-after-too-many-wrong-codes
  (let [app (help/app)]
    (user-m/add-user help/*db* "lock@example.org" "lockuser" "password1234")
    (email/expect-mock-emails 1)
    (let [state (-> (session app)
                    (login-as "lockuser" "password1234")
                    (follow-redirect))]
      (is (true? (email/wait-for-mock-emails)))
      (let [good (latest-short-code)
            bad  (if (= "000000" good) "111111" "000000")
            state (reduce (fn [st _]
                            (-> st
                                (kerodon.core/fill-in "Verification Code" bad)
                                (press "Verify")
                                (follow-redirect)))
                          state
                          (range user-m/max-email-verification-attempts))]
        ;; even the right code is now rejected
        (-> state
            (kerodon.core/fill-in "Verification Code" good)
            (press "Verify")
            (follow-redirect)
            (within [:div#notice]
              (has (text? "Too many incorrect attempts. Please request a new code."))))
        (is (false? (:email_verified (user-m/find-user help/*db* "lockuser"))))))))

(deftest changing-email-requires-verification-before-using-the-app
  (let [app (help/app)]
    (register-as (session app) "fixture" "fixture@example.org" "password1234")
    ;; email-changed (old + new) + verification email
    (email/expect-mock-emails 3)
    (let [state (-> (session app)
                    (login-as "fixture" "password1234")
                    (follow-redirect)
                    (follow "profile")
                    (kerodon.core/fill-in "Email" "fixture2@example.org")
                    (kerodon.core/fill-in "Current password" "password1234")
                    (press "Update")
                    (follow-redirect)
                    (follow-redirect)
                    (has (status? 200))
                    (within [:div.small-section :> :h1]
                      (has (text? "Please verify your email address."))))]
      (is (true? (email/wait-for-mock-emails)))
      ;; the rest of the app is off limits until verified
      (-> state
          (visit "/")
          (follow-redirect)
          (within [:div.small-section :> :h1]
            (has (text? "Please verify your email address."))))
      (-> state
          (visit "/profile")
          (follow-redirect)
          (within [:div.small-section :> :h1]
            (has (text? "Please verify your email address."))))
      ;; entering the code unlocks the app again
      (-> state
          (kerodon.core/fill-in "Verification Code" (latest-short-code))
          (press "Verify")
          (follow-redirect)
          (within [:.light-article :> :h1]
            (has (text? "Dashboard (fixture)")))
          (visit "/profile")
          (has (status? 200))
          (within [:div.small-section :> :h1]
            (has (text? "Profile (fixture)")))))))
