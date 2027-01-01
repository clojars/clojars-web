(ns clojars.db.migrate
  (:require
   [clojars.db :as db]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [next.jdbc :as jdbc]
   [next.jdbc.sql :as sql])
  (:import
   (java.io
    File)))

(set! *warn-on-reflection* true)

(defn initial-schema [tx]
  (doseq [^String cmd (map str/trim
                           (-> (str "queries" File/separator "clojars.sql")
                               io/resource
                               slurp
                               (str/split #";\s*")))
          :when (not (.isEmpty cmd))
          :when (not (re-find #"^\s*--" cmd))]
    (db/do-commands tx [cmd])))

;; migrations mechanics

(defn run-and-record [migration tx]
  (println "Running migration:" (:name (meta migration)))
  (migration tx)
  (sql/insert! tx
               :migrations
               {:name       (-> migration (meta) :name (str))
                :created_at (db/get-time)}))

(defn- add-deploy-tokens-table
  [tx]
  (db/do-commands tx
                  [(str "create table deploy_tokens "
                        "(id serial not null primary key,"
                        " user_id integer not null references users(id) on delete cascade,"
                        " name text not null,"
                        " token text unique not null,"
                        " created timestamp not null default current_timestamp,"
                        " updated timestamp not null default current_timestamp,"
                        " disabled boolean not null default false)")]))

(defn- add-last-used-to-deploy-tokens-table
  [tx]
  (db/do-commands tx
                  [(str "alter table deploy_tokens "
                        "add last_used timestamp default null")]))

(defn- add-group-and-jar-to-deploy-tokens-table
  [tx]
  (db/do-commands tx
                  [(str "alter table deploy_tokens "
                        "add group_name text default null,"
                        "add jar_name text default null")]))

(defn- add-mfa-fields-to-users-table
  [tx]
  (db/do-commands tx
                  [(str "alter table users "
                        "add otp_secret_key text default null,"
                        "add otp_recovery_code text default null,"
                        "add otp_active boolean default false")]))

(defn- add-hash-to-deploy-tokens-table
  [tx]
  (db/do-commands tx
                  [(str "alter table deploy_tokens "
                        "add token_hash text default null")]))

(defn- add-group-verifications-table
  [tx]
  (db/do-commands tx
                  [(str "create table group_verifications "
                        "(id serial not null primary key,"
                        "group_name text unique not null,"
                        "verified_by text not null,"
                        "created timestamp not null default current_timestamp)")]))

(defn- add-audit-table
  [tx]
  (db/do-commands tx
                  [(str "create table audit "
                        "(\"user\" text,"
                        "group_name text,"
                        "jar_name text,"
                        "version text,"
                        "message text,"
                        "tag text not null,"
                        "created timestamp not null default current_timestamp)")]))

(defn- add-single-use-to-tokens
  [tx]
  (db/do-commands tx
                  ["create type single_use_status as enum ('no', 'yes', 'used')"
                   "alter table deploy_tokens add single_use single_use_status default 'no'"]))

(defn- add-expires-at-to-tokens
  [tx]
  (db/do-commands tx
                  ["alter table deploy_tokens add expires_at timestamp"]))

(defn- add-send-deploy-emails-to-users
  [tx]
  (db/do-commands tx
                  ["alter table users add send_deploy_emails boolean default false"]))

(defn- add-indexes-to-deps-table
  [tx]
  (db/do-commands tx
                  ["create index deps_idx0 on deps (dep_group_name, dep_jar_name)"
                   "create index deps_idx1 on deps (group_name, jar_name, version)"]))

(defn- add-group-settings-table
  [tx]
  (db/do-commands tx
                  [(str "create table group_settings "
                        "(group_name text primary key,"
                        "require_mfa_to_deploy bool,"
                        "updated timestamp not null default current_timestamp)")]))

(defn- rename-groups-to-permissions
  [tx]
  (db/do-commands
   tx
   ["alter table groups rename to permissions"
    "alter table permissions rename column name to group_name"]))

(defn- add-scope-to-permissions
  [tx]
  (db/do-commands
   tx
   ["alter table permissions add scope text default '*' not null"
    "create index permissions_idx0 on permissions (group_name, scope)"]))

;; This makes the release feed faster
(defn- add-created-index-to-jars-table
  [tx]
  (db/do-commands tx
                  ["create index jars_idx_created on jars (created)"]))

(defn- enable-send-deploy-emails-for-existing-users
  [tx]
  (db/do-commands tx
                  ["update users set send_deploy_emails = true where send_deploy_emails = false and created < '2022-03-14'"]))

(defn- add-sessions-table
  [tx]
  (db/do-commands tx
                  [(str "CREATE TABLE session_store ("
                        "session_id VARCHAR(36) NOT NULL PRIMARY KEY,"
                        "idle_timeout BIGINT,"
                        "absolute_timeout BIGINT,"
                        "value BYTEA"
                        ")")]))

(defn- add-email-verification-to-users
  [tx]
  (db/do-commands
   tx
   [(str "alter table users "
         "add email_verified boolean not null default false, "
         "add email_verified_at timestamp, "
         "add email_verification_code text, "
         "add email_verification_code_created_at timestamp")]))

(defn- add-merged-usernames-to-users
  [tx]
  (db/do-commands
   tx
   ["alter table users add merged_usernames text[]"
    "CREATE INDEX users_merged_usernames_idx ON users USING gin (merged_usernames)"]))

(defn- add-unique-constraint-to-users-email
  [tx]
  (db/do-commands
   tx
   ["alter table users add constraint users_email_unique unique (email)"]))

(defn- change-users-email-to-citext
  [tx]
  (db/do-commands
   tx
   ["create extension if not exists citext"
    "alter table users alter column email type citext"]))

(defn- add-email-verification-short-code-to-users
  [tx]
  (db/do-commands
   tx
   ["alter table users add email_verification_short_code text"]))

(defn- add-email-verification-failed-attempts-to-users
  [tx]
  (db/do-commands
   tx
   ["alter table users add email_verification_failed_attempts integer not null default 0"]))

(def migrations
  [#'initial-schema
   #'add-deploy-tokens-table
   #'add-last-used-to-deploy-tokens-table
   #'add-group-and-jar-to-deploy-tokens-table
   #'add-mfa-fields-to-users-table
   #'add-hash-to-deploy-tokens-table
   #'add-group-verifications-table
   #'add-audit-table
   #'add-single-use-to-tokens
   #'add-expires-at-to-tokens
   #'add-send-deploy-emails-to-users
   #'add-indexes-to-deps-table
   #'add-group-settings-table
   #'rename-groups-to-permissions
   #'add-scope-to-permissions
   #'add-created-index-to-jars-table
   #'enable-send-deploy-emails-for-existing-users
   #'add-sessions-table
   #'add-email-verification-to-users
   #'add-merged-usernames-to-users
   #'add-unique-constraint-to-users-email
   #'change-users-email-to-citext
   #'add-email-verification-short-code-to-users
   #'add-email-verification-failed-attempts-to-users])

(defn migrate [db]
  (db/do-commands db
                  [(str "create table if not exists migrations "
                        "(name varchar not null, "
                        "created_at timestamp not null default current_timestamp)")])
  (jdbc/with-transaction [tx db]
    (let [has-run? (into #{}
                         (map :migrations/name)
                         (sql/query tx ["SELECT name FROM migrations"]))]
      (doseq [m migrations
              :when (not (has-run? (str (:name (meta m)))))]
        (run-and-record m tx)))))
