(ns clojars.integration.users-test
  (:require
   [clojars.email :as email]
   [clojars.integration.steps :refer [disable-mfa enable-mfa fill-in-captcha login-as
                                      register-as register-unverified-as]]
   [clojars.models.user :as user-m]
   ;; for defmethods
   [clojars.notifications.user]
   [clojars.test-helper :as help]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [kerodon.core :refer [fill-in follow follow-redirect
                         press session visit within]]
   [kerodon.test :refer [has status? text? value?]]
   [one-time.core :as ot]))

(use-fixtures :each
  help/default-fixture
  help/with-clean-database
  help/run-test-app)

(deftest user-can-register
  (-> (session (help/app))
      (register-unverified-as "dantheman" "test@example.org" "password1234")
      (follow-redirect)
      (has (status? 200))
      (within [:div.small-section :> :h1]
        (has (text? "Please verify your email address.")))))

(deftest user-registering-with-upcase-email-gets-downcased
  (-> (session (help/app))
      (register-as "dantheman" "Test@example.org" "password1234")
      (has (status? 200))
      (within [:div.light-article :> :h1]
        (has (text? "Dashboard (dantheman)"))))
  (is (= "test@example.org" (:email (user-m/find-user help/*db* "dantheman")))))

(deftest user-registering-with-email-of-existing-user-shows-error
  (register-as (session (help/app)) "dantheman" "test@example.org" "password1234")
  (-> (session (help/app))
      (register-unverified-as "dantheman2" "test@example.org" "password1234")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "A user already exists with this email")))))

(deftest user-registering-with-upcase-email-of-existing-user-shows-error
  (register-as (session (help/app)) "dantheman" "test@example.org" "password1234")
  (-> (session (help/app))
      (register-unverified-as "dantheman2" "Test@example.org" "password1234")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "A user already exists with this email")))))

(deftest bad-registration-info-should-show-error
  (-> (session (help/app))
      (register-as "fixture" "fixture@example.org" "password1234"))
  (user-m/append-merged-usernames help/*db* "fixture" ["mergeduser"])
  (-> (session (help/app))
      (visit "/")
      (follow "register")
      (has (status? 200))
      (within [:title]
        (has (text? "Register - Clojars")))

      (fill-in "Email" "test@example.org")
      (fill-in "Username" "dantheman")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Password can't be blankPassword must be 12 characters or longer")))

      (fill-in "Email" "test@example.org")
      (fill-in "Username" "dantheman")
      (fill-in "Password" (apply str (range 123)))
      (fill-in "Confirm password" (apply str (range 123)))
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Password must be 256 or fewer characters")))

      (fill-in "Password" "password1234")
      (fill-in "Email" "test@example.com")
      (fill-in "Username" "dantheman")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (has (value? [:input#username] "dantheman"))
      (has (value? [:input#email] "test@example.com"))
      (within [:div.error :ul :li]
        (has (text? "Password and confirm password must match")))

      (fill-in "Email" "")
      (fill-in "Username" "dantheman")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Email can't be blankEmail is not valid")))

      (fill-in "Email" "not-an-email@adf@")
      (fill-in "Username" "dantheman")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Email is not valid")))

      (fill-in "Email" (apply str "too-long@foo."
                              (repeat 250 "a")))
      (fill-in "Username" "dantheman")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Email must be 256 or fewer characters")))

      (fill-in "Email" "test@example.org")
      (fill-in "Username" "")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Username must consist only of lowercase letters, numbers, hyphens and underscores.Username can't be blank")))
      (fill-in "Username" "<script>")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Username must consist only of lowercase letters, numbers, hyphens and underscores.")))

      (fill-in "Username" "fixture")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Username is already taken")))

      (fill-in "Username" "mergeduser")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha)
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Username is already taken")))

      (fill-in "Username" "fixture2")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha "bad-value")
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Captcha response is invalid.")))
      (fill-in "Username" "fixture2")
      (fill-in "Password" "password1234")
      (fill-in "Confirm password" "password1234")
      (fill-in-captcha "")
      (press "Register")
      (has (status? 200))
      (within [:div.error :ul :li]
        (has (text? "Captcha response is invalid.")))))

(deftest user-can-log-in-with-merged-username
  (register-as (session (help/app)) "dantheman" "test@example.org" "password1234")
  (user-m/append-merged-usernames help/*db* "dantheman" ["mergeduser"])
  (-> (session (help/app))
      (login-as "mergeduser" "password1234")
      (follow-redirect)
      (within [:div.light-article :> :h1]
        (has (text? "Dashboard (dantheman)")))))

(deftest user-can-update-info
  ;; Changing both email and password: both update immediately.
  ;; The user must re-login (password invalidated) and then verify the new email.
  (let [app (help/app)]
    (register-as (session app) "fixture" "fixture@example.org" "password1234")
    ;; email-changed (x2: old+new addresses) + password-changed (x1) + verification email (x1) = 4
    (email/expect-mock-emails 4)
    (-> (session app)
        (login-as "fixture" "password1234")
        (follow-redirect)
        (follow "profile")
        (fill-in "Email" "fixture2@example.org")
        (fill-in "Current password" "password1234")
        (fill-in "New password" "password1234b")
        (fill-in "Confirm new password" "password1234b")
        (press "Update")
        (follow-redirect)
        (within [:div#notice]
          (has (text? "Your password was updated. Please log in again.")))
        (within [:div.small-section :> :h1]
          (has (text? "Login"))))
    (is (true? (email/wait-for-mock-emails)))
    (is (= #{"Your Clojars email was changed"
             "Your Clojars password was changed"
             "Confirm your Clojars email address"}
           (into #{} (map second) @email/mock-emails)))
    ;; Email is updated in the DB but unverified
    (is (= "fixture2@example.org" (:email (user-m/find-user help/*db* "fixture"))))
    (is (false? (:email_verified (user-m/find-user help/*db* "fixture"))))))

(deftest user-can-update-just-email
  (let [app (help/app)]
    (register-as (session app) "fixture" "fixture@example.org" "password1234")
    ;; email-changed (x2: old+new) + verification email to new address = 3
    (email/expect-mock-emails 3)
    (let [auth-state (-> (session app)
                         (login-as "fixture" "password1234")
                         (follow-redirect))]
      (-> auth-state
          (follow "profile")
          (fill-in "Email" "fixture2@example.org")
          (fill-in "Current password" "password1234")
          (press "Update")
          ;; the profile redirect is intercepted by middleware, since the new email
          ;; is verified, so we have to follow two redirects
          (follow-redirect)
          (follow-redirect)
          (has (status? 200))
          (within [:div.small-section :> :h1]
            (has (text? "Please verify your email address."))))
      (is (true? (email/wait-for-mock-emails)))
      (is (= "fixture2@example.org" (:email (user-m/find-user help/*db* "fixture"))))
      (is (false? (:email_verified (user-m/find-user help/*db* "fixture"))))
      (is (= #{"Your Clojars email was changed" "Confirm your Clojars email address"}
             (into #{} (map second) @email/mock-emails))))))

(deftest user-cannot-update-email-to-another-users-email
  (let [app (help/app)]
    (register-as (session app) "fixture" "fixture@example.org" "password1234")
    (register-as (session app) "fixture2" "fixture2@example.org" "password1234")
    (-> (session app)
        (login-as "fixture2" "password1234")
        (follow-redirect)
        (follow "profile")
        (fill-in "Email" "fixture@example.org")
        (fill-in "Current password" "password1234")
        (press "Update")
        (within [:div.error :ul :li]
          (has (text? "A user already exists with this email"))))))

(deftest user-can-update-just-password
  (let [app (help/app)]
    (register-as (session app) "fixture" "fixture@example.org" "password1234")
    (email/expect-mock-emails 1)
    (-> (session app)
        (login-as "fixture" "password1234")
        (follow-redirect)
        (follow "profile")
        (fill-in "Current password" "password1234")
        (fill-in "New password" "password1234b")
        (fill-in "Confirm new password" "password1234b")
        (press "Update")
        (follow-redirect)
        (within [:div#notice]
          (has (text? "Your password was updated. Please log in again.")))
        (within [:div.small-section :> :h1]
          (has (text? "Login")))
        (login-as "fixture" "password1234b")
        (follow-redirect)
        (has (status? 200))
        (within [:div.light-article :> :h1]
          (has (text? "Dashboard (fixture)"))))
    (is (true? (email/wait-for-mock-emails)))
    (let [[address title body] (first @email/mock-emails)]
      (is (= "fixture@example.org" address))
      (is (= "Your Clojars password was changed" title))
      (is (re-find #"has changed the password on your 'fixture'" body))
      (is (re-find #"Client IP" body)))
    (help/assert-email-user-footer [["fixture@example.org" "fixture"]]
                                   @email/mock-emails)))

(deftest changing-password-invalidates-other-sessions
  (let [app (help/app)]
    (register-as (session app) "fixture" "fixture@example.org" "password1234")
    (let [;; Session A logs in.
          session-a (-> (session app)
                        (login-as "fixture" "password1234")
                        (follow-redirect))
          ;; Session B logs in concurrently as the same user.
          session-b (-> (session app)
                        (login-as "fixture" "password1234")
                        (follow-redirect))]
      (-> session-b
          (visit "/profile")
          (has (status? 200))
          (within [:title]
            (has (text? "Profile (fixture) - Clojars"))))
      ;; Change password from session A.
      (-> session-a
          (visit "/profile")
          (fill-in "Current password" "password1234")
          (fill-in "New password" "password1234b")
          (fill-in "Confirm new password" "password1234b")
          (press "Update")
          (follow-redirect)
          (within [:div.small-section :> :h1]
            (has (text? "Login"))))
      ;; Session B should now be logged out — visiting /profile redirects to /login.
      (-> session-b
          (visit "/profile")
          (follow-redirect)
          (within [:div.small-section :> :h1]
            (has (text? "Login")))))))

(deftest password-reset-invalidates-existing-sessions
  (let [app (help/app)]
    (register-as (session app) "fixture" "fixture@example.org" "password1234")
    (let [;; Existing logged-in session before the reset.
          session-a (-> (session app)
                        (login-as "fixture" "password1234")
                        (follow-redirect))]
      (-> session-a
          (visit "/profile")
          (has (status? 200)))
      ;; Trigger the reset flow and submit a new password.
      (email/expect-mock-emails 1)
      (-> (session app)
          (visit "/")
          (follow "login")
          (follow "Forgot your username or password?")
          (fill-in "Email or Username" "fixture")
          (press "Email me a password reset link"))
      (is (true? (email/wait-for-mock-emails)))
      (let [[_ _ message] (first @email/mock-emails)
            [_ reset-password-link]
            (re-find
             #"To continue with the reset password process, click on the following link:\n\n([^ ]+)\n\n"
             message)]
        (help/assert-email-user-footer [["fixture@example.org" "fixture"]]
                                       @email/mock-emails)
        (-> (session app)
            (visit reset-password-link)
            (fill-in "New password" "password1234c")
            (fill-in "Confirm new password" "password1234c")
            (press "Update my password")
            (follow-redirect)
            (within [:div.small-section :> :h1]
              (has (text? "Login")))))
      ;; Session A is no longer authenticated.
      (-> session-a
          (visit "/profile")
          (follow-redirect)
          (within [:div.small-section :> :h1]
            (has (text? "Login")))))))

(deftest bad-update-info-should-show-error
  (let [app (help/app)]
    (register-as (session app) "fixture" "fixture@example.org" "password1234")
    (-> (session app)
        (login-as "fixture" "password1234")
        (follow-redirect)
        (follow "profile")
        (has (status? 200))
        (within [:title]
          (has (text? "Profile (fixture) - Clojars")))

        (fill-in "Current password" "")
        (press "Update")
        (has (status? 200))
        (within [:div.error :ul :li]
          (has (text? "Current password can't be blankCurrent password is incorrect")))

        (fill-in "Current password" "wrong-password")
        (press "Update")
        (has (status? 200))
        (within [:div.error :ul :li]
          (has (text? "Current password is incorrect")))

        (fill-in "New password" "newpassword1")
        (fill-in "Confirm new password" "newpassword1")
        (press "Update")
        (has (status? 200))
        (within [:div.error :ul :li]
          (has (text? "Current password can't be blankCurrent password is incorrect")))

        (fill-in "Current password" "password1234")
        (fill-in "New password" "newpassword1")
        (press "Update")
        (has (status? 200))
        (within [:div.error :ul :li]
          (has (text? "Password and confirm password must match")))

        (fill-in "Current password" "password1234")
        (fill-in "Email" "")
        (press "Update")
        (has (status? 200))
        (within [:div.error :ul :li]
          (has (text? "Email can't be blankEmail is not valid"))))))

(deftest user-can-get-new-password
  (email/expect-mock-emails 1)
  (-> (session (help/app))
      (register-as "fixture" "fixture@example.org" "password1234"))
  (-> (session (help/app))
      (visit "/")
      (follow "login")
      (follow "Forgot your username or password?")
      (fill-in "Email or Username" "fixture")
      (press "Email me a password reset link")
      (has (status? 200))
      (within [:p]
        (has (text? "If your account was found, you should get an email with a link to reset your password soon."))))
  (let [[to subject message :as email] (first @email/mock-emails)]
    (is email)
    (is (= "fixture@example.org" to))
    (is (= "Password reset for Clojars" subject))
    (let [password "some-secret!"
          [_ reset-password-link]
          (re-find
           #"Hello,\n\nWe received a request from someone, hopefully you, to reset the password of the clojars user: fixture.\n\nTo continue with the reset password process, click on the following link:\n\n([^ ]+)\n\n"
           message)]
      (help/assert-email-user-footer [["fixture@example.org" "fixture"]]
                                     @email/mock-emails)
      (is (re-find #"Client IP" message))
      (is (string? reset-password-link))
      (email/expect-mock-emails 1)
      (-> (session (help/app))
          (visit reset-password-link)
          (has (status? 200))
          (fill-in "New password" password)
          (fill-in "Confirm new password" password)
          (press "Update my password")
          (follow-redirect)
          (has (status? 200))
          (within [:div.small-section :> :h1]
            (has (text? "Login")))
          ;; can login with new password
          (login-as "fixture" password)
          (follow-redirect)
          (has (status? 200))
          (within [:div.light-article :> :h1]
            (has (text? "Dashboard (fixture)"))))))
  (is (true? (email/wait-for-mock-emails)))
  (let [[address title body] (first @email/mock-emails)]
    (is (= "fixture@example.org" address))
    (is (= "Your Clojars password was changed" title))
    (is (re-find #"has changed the password on your 'fixture'" body))
    (is (re-find #"Client IP" body))))

(deftest unverified-user-can-reset-password-but-must-still-verify-email
  ;; Forgot-password must work for unverified accounts, since it's the recovery
  ;; path for accounts that can't otherwise get in. It doesn't pass through the
  ;; login gate, so the user is only asked to verify on the following login.
  (let [app (help/app)
        password "some-secret!"]
    (user-m/add-user help/*db* "fixture@example.org" "fixture" "password1234")
    (is (false? (:email_verified (user-m/find-user help/*db* "fixture"))))
    (email/expect-mock-emails 1)
    (-> (session app)
        (visit "/forgot-password")
        (fill-in "Email or Username" "fixture")
        (press "Email me a password reset link")
        (has (status? 200))
        (within [:p]
          (has (text? "If your account was found, you should get an email with a link to reset your password soon."))))
    (is (true? (email/wait-for-mock-emails)))
    (let [[to subject message] (first @email/mock-emails)
          [_ reset-link] (re-find #"click on the following link:\n\n([^ ]+)\n\n" message)]
      (is (= "fixture@example.org" to))
      (is (= "Password reset for Clojars" subject))
      (is (string? reset-link))
      (email/clear-mock-emails)
      ;; password-changed notification + verification email on the next login
      (email/expect-mock-emails 2)
      (-> (session app)
          (visit reset-link)
          (has (status? 200))
          (fill-in "New password" password)
          (fill-in "Confirm new password" password)
          (press "Update my password")
          (follow-redirect)
          (has (status? 200))
          (within [:div#notice]
            (has (text? "Your password was updated.")))
          ;; the new password works, but login still requires verification
          (login-as "fixture" password)
          (follow-redirect)
          (has (status? 200))
          (within [:div.small-section :> :h1]
            (has (text? "Please verify your email address."))))
      (is (true? (email/wait-for-mock-emails)))
      (is (= #{"Your Clojars password was changed"
               "Confirm your Clojars email address"}
             (into #{} (map second) @email/mock-emails))))))

(deftest user-can-enter-invalid-email-for-password-reset
  (email/expect-mock-emails 0)
  (-> (session (help/app))
      (register-as "fixture" "fixture@example.org" "password1234"))
  ;; force an invalid email address
  (user-m/update-user help/*db* "fixture" "" nil)
  (-> (session (help/app))
      (visit "/")
      (follow "login")
      (follow "Forgot your username or password?")
      (fill-in "Email or Username" "fixture")
      (press "Email me a password reset link")
      (has (status? 200))
      (within [:p]
        (has (text? "If your account was found, you should get an email with a link to reset your password soon."))))
  (is (empty? @email/mock-emails)))

(deftest bad-reset-code-shows-message
  (-> (session (help/app))
      (visit "/password-resets/this-code-does-not-exist")
      (has (status? 200))
      (within [:p]
        (has (text? "The reset code was not found. Please ask for a new code in the forgot password page")))))

(deftest users-can-be-viewed
  (let [app (help/app)]
    (register-as (session app) "dantheman" "test@example.org" "password1234")
    (-> (session app)
        (visit "/users/dantheman")
        (within [:div.light-article :> :h1]
          (has (text? "dantheman"))))))

(deftest user-is-emailed-when-activating-and-deactivating-mfa
  (register-as (session (help/app)) "fixture" "fixture@example.org" "password1234")
  (email/expect-mock-emails 1)
  (let [[otp-secret] (enable-mfa (session (help/app)) "fixture" "password1234")
        _ (is (true? (email/wait-for-mock-emails)))
        [address title body] (first @email/mock-emails)]
    (is (= "fixture@example.org" address))
    (is (= "Two-factor auth was enabled on your Clojars account" title))
    (is (re-find #"'fixture'" body))
    (help/assert-email-user-footer [["fixture@example.org" "fixture"]]
                                   @email/mock-emails)

    (testing "when manually disabled"
      (email/expect-mock-emails 1)
      (disable-mfa (session (help/app)) "fixture" "password1234" otp-secret)
      (is (true? (email/wait-for-mock-emails)))
      (let [[address title body] (first @email/mock-emails)]
        (is (= "fixture@example.org" address))
        (is (= "Two-factor auth was disabled on your Clojars account" title))
        (is (re-find #"'fixture'" body))
        (is (re-find #"manually disabled" body))
        (is (re-find #"Client IP" body))))
    (help/assert-email-user-footer [["fixture@example.org" "fixture"]]
                                   @email/mock-emails)

    (testing "when recovery code used"
      (email/expect-mock-emails 2)
      (let [[_otp-secret recovery-code] (enable-mfa (session (help/app)) "fixture" "password1234")]
        (login-as (session (help/app)) "fixture" "password1234" recovery-code)
        ;; wait for the enable then recovery emails to be sent
        (is (true? (email/wait-for-mock-emails)))
        (let [[address title body] (second @email/mock-emails)]
          (is (= "fixture@example.org" address))
          (is (= "Two-factor auth was disabled on your Clojars account" title))
          (is (re-find #"'fixture'" body))
          (is (re-find #"your recovery code" body)))
        (help/assert-email-user-footer [["fixture@example.org" "fixture"]]
                                       @email/mock-emails)))))

(deftest user-cannot-disable-mfa-with-invalid-code
  (register-as (session (help/app)) "fixture" "fixture@example.org" "password1234")
  (let [[otp-secret] (enable-mfa (session (help/app)) "fixture" "password1234")]
    (-> (session (help/app))
        (login-as "fixture" "password1234" (ot/get-totp-token otp-secret))
        (follow-redirect)
        (visit "/mfa")
        (fill-in "Two-Factor Code" (inc (ot/get-totp-token otp-secret)))
        (press "Disable two-factor authentication")
        (follow-redirect)
        (within [:div#notice]
          (has (text? "Two-factor code incorrect.")))
        (within [:strong]
          (has (text? "enabled."))))))


