(ns clojars.routes.repo
  (:require
   [cheshire.core :as json]
   [clojars.auth :as auth :refer [with-account]]
   [clojars.credential-scan :as credential-scan]
   [clojars.errors :refer [report-error]]
   [clojars.event :as event]
   [clojars.file-utils :as fu]
   [clojars.gradle :as gradle]
   [clojars.log :as log]
   [clojars.maven :as maven]
   [clojars.models.deploy-token :as deploy-token-m]
   [clojars.models.group-setting :as group-setting-m]
   [clojars.models.jar :as jar-m]
   [clojars.models.permission :as permission-m]
   [clojars.models.user :as user-m]
   [clojars.search :as search]
   [clojars.storage :as storage]
   [clojars.util :as util]
   [clojure.edn :as edn]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [comb.template :as comb]
   [compojure.core :as compojure :refer [PUT]]
   [compojure.route :refer [not-found]]
   [medley.core :as medley]
   [ring.util.codec :as codec]
   [ring.util.response :as response])
  (:import
   (java.io
    File
    IOException)
   (java.util
    UUID)
   org.apache.commons.io.FileUtils))

(set! *warn-on-reflection* true)

(defn save-to-file
  [^File dest input]
  (-> dest
      .getParentFile
      .mkdirs)
  (io/copy input dest)
  dest)

(defn- try-save-to-file
  [^File dest input]
  (try
    (save-to-file dest input)
    (catch IOException e
      (.delete dest)
      (throw e))))

(defn- pom?
  [^File file]
  (let [^String filename (if (string? file) file (.getName file))]
    (.endsWith filename ".pom")))

(defn- module?
  [^File file]
  (let [^String filename (if (string? file) file (.getName file))]
    (.endsWith filename ".module")))

(def metadata-edn "_metadata.edn")

(defn read-metadata [dir]
  (let [md-file (io/file dir metadata-edn)]
    (when (.exists md-file)
      (edn/read-string (slurp md-file)))))

(defn- token-from-session
  [{:as _session :cemerick.friend/keys [identity]}]
  (let [{:keys [authentications current]} identity]
    (get-in authentications [current :token])))

(defn- write-metadata
  [session dir group-name group-path artifact version timestamp-version]
  (let [token-id (:id (token-from-session session))
        metadata (medley/assoc-some
                  (read-metadata dir)
                  :group group-name
                  :group-path group-path
                  :name artifact
                  :version version
                  :timestamp-version timestamp-version
                  :token-id token-id)]
    (spit (io/file dir metadata-edn) (pr-str metadata))))

(defn- equal-if-present
  [a b]
  (if (and a b) (= a b) true))


(def ^:private upload-dir-lock (Object.))

(defn find-upload-dir
  ^File [group artifact version timestamp-version session]
  ;; Lock to prevent concurrent artifact uploads for the same deploy from
  ;; creating two different upload dirs. HttpTransporter uploads some artifacts
  ;; in parallel.
  (locking upload-dir-lock
    (let [token-id (:id (token-from-session session))
          parent-upload-dir (io/file "tmp"
                                     group
                                     artifact
                                     (format "token-%s" token-id))
          upload-dirs (.listFiles parent-upload-dir)]
      (if-let [dir (some (fn [^File dir]
                           (let [metadata (read-metadata dir)]
                             (when (and dir
                                        (.exists dir)
                                        (equal-if-present (:version metadata) version)
                                        (equal-if-present (:timestamp-version metadata)
                                                          timestamp-version))
                               dir)))
                         ;; We reverse sort the upload dirs to get the newer dirs
                         ;; first (the dir name includes the creation time in
                         ;; millis). When we are finalizing a deploy, we don't
                         ;; have the version, since the finalize is triggered by
                         ;; the maven-metadata.xml upload, which isn't versioned.
                         ;; This means we use whatever dir for the group+artifact
                         ;; that we find first, which may not be the correct dir.
                         (sort #(compare %2 %1) upload-dirs))]
        dir
        (doto (io/file parent-upload-dir
                       (format "%s-%s" (System/currentTimeMillis) (UUID/randomUUID)))
          (FileUtils/forceMkdir))))))

(def ^:private ^:dynamic *db*
  "Used to avoid passing the db to every fn that needs to audit."
  nil)

(def ^:private failure-details
  ;; These use comb for templating, and can access any key in the metadata passed to throw-invalid
  {:central-shadow                              {:title   "Cannot shadow Maven Central"
                                                 :details "shadowing Maven Central artifacts is not allowed. See https://bit.ly/3rTLqxZ"}
   :central-shadow-check-failure                {:title   "Maven Central shadow check failed"
                                                 :details "failed to contact Maven Central to verify project name. See https://bit.ly/3rTLqxZ"}
   :gradle-module-invalid                       {:title   "Invalid Gradle module"
                                                 :details "failed to parse Gradle module. Message: <%= message %>"}
   :gradle-module-latest-metaversion-dependency {:title   "Invalid Gradle module"
                                                 :details "the Gradle module includes a dependency with a version of 'latest.integration' or 'latest.release'. See https://bit.ly/44Z4Ggp"}
   :gradle-module-mismatch-group                {:title   "Invalid Gradle module"
                                                 :details "the component group in the gradle module (<%= module-value %>) does not match the group you are deploying to (<%= value %>)"}
   :gradle-module-mismatch-module               {:title   "Invalid Gradle module"
                                                 :details "the component module in the gradle module (<%= module-value %>) does not match the module you are deploying to (<%= value %>)"}
   :gradle-module-mismatch-version              {:title   "Invalid Gradle module"
                                                 :details "the component version in the gradle module (<%= module-value %>) does not match the version you are deploying to (<%= value %>)"}
   :gradle-module-range-dependency              {:title   "Invalid Gradle module"
                                                 :details "the Gradle module includes a dependency with a version range. See https://bit.ly/44Z4Ggp"}
   :gradle-module-snapshot-dependency           {:title   "Invalid Gradle module"
                                                 :details "the Gradle module includes a dependency with a SNAPSHOT version. See https://bit.ly/44Z4Ggp"}
   :group-no-access                             {:title   "Deploy group not accessible"
                                                 :details "You don't have access to the '<%= group %>/<%= project %>' project"}
   :group-non-existent                          {:title   "Deploy group does not exist"
                                                 :details "Group '<%= group %>' doesn't exist. See https://bit.ly/3MuKGXO"}
   :group-non-verified                          {:title   "Deploy group isn't verified"
                                                 :details "Group '<%= group %>' isn't verified, so can't contain new projects. See https://bit.ly/3MuKGXO"}
   :group-requires-mfa                          {:title   "Deploy group requires MFA"
                                                 :details "The group '<%= group %>' requires you to have two-factor auth enabled to deploy. See https://bit.ly/45qrtA8"}
   :file-contains-deploy-token                  {:title   "Credential found in artifact"
                                                 :details "<%= location %> contains a Clojars deploy token. If the token was active, it has been disabled and its owner emailed. Remove it, create a new token, and deploy again"}
   :file-contains-password                      {:title   "Credential found in artifact"
                                                 :details "<%= location %> contains a password. Remove it and deploy again. If it was committed or shared anywhere, change it"}
   :file-invalid-checksum                       {:title   "Invalid checksum"
                                                 :details "invalid <%= checksum-type %> checksum for <%= filename %>"}
   :file-missing-checksum                       {:title   "File missing checksum"
                                                 :details "no checksums provided for <%= filename %>"}
   :file-missing-signature                      {:title   "File missing signature"
                                                 :details "file <%= filename %> has no <%= signature-type %> signature"}
   :maven-metadata-file-invalid                 {:title   "Invalid maven-metadata.xml file"
                                                 :details "failed to parse maven-metadata.xml file. Message: <%= message %>"}
   :password-not-token                          {:title   "No deploy token provided"
                                                 :details "a deploy token is required to deploy. See https://bit.ly/3LmCclv"}
   :pom-file-latest-metaversion-dependency      {:title   "Invalid POM file"
                                                 :details "the POM file includes a dependency with a version of 'LATEST' or 'RELEASE'. See https://bit.ly/44Z4Ggp"}
   :pom-file-invalid                            {:title   "Invalid POM file"
                                                 :details "failed to parse POM file. Message: <%= message %>"}
   :pom-file-mismatch-group                     {:title   "Invalid POM file"
                                                 :details "the group in the pom (<%= pom-value %>) does not match the group you are deploying to (<%= value %>)"}
   :pom-file-mismatch-name                      {:title   "Invalid POM file"
                                                 :details "the name in the pom (<%= pom-value %>) does not match the name you are deploying to (<%= value %>)"}
   :pom-file-mismatch-version                   {:title   "Invalid POM file"
                                                 :details "the version in the pom (<%= pom-value %>) does not match the version you are deploying to (<%= value %>)"}
   :pom-file-missing                            {:title   "Missing POM file"
                                                 :details "No POM file was uploaded"}
   :pom-file-missing-license                    {:title   "Invalid POM file"
                                                 :details "the POM file does not include a license. See https://bit.ly/3PQunZU"}
   :pom-file-range-dependency                   {:title   "Invalid POM file"
                                                 :details "the POM file includes a dependency with a version range. See https://bit.ly/44Z4Ggp"}
   :pom-file-snapshot-dependency                {:title   "Invalid POM file"
                                                 :details "the POM file includes a dependency with a SNAPSHOT version. See https://bit.ly/44Z4Ggp"}
   :project-name-invalid                        {:title   "Invalid project name"
                                                 :details "project names must consist solely of lowercase letters, numbers, hyphens and underscores. See https://bit.ly/3MuL20A"}
   :redeploy-non-snapshot                       {:title   "Non-SNAPSHOT redeploy"
                                                 :details "redeploying non-snapshots is not allowed. See https://bit.ly/3EYzhwT"}
   :token-single-use-used                       {:title   "Deploy token used"
                                                 :details "The provided single-use token has already been used"}
   :token-scope-mismatch                        {:title   "Deploy token scope mismatch"
                                                 :details "The provided token's scope doesn't allow deploying this artifact. See https://bit.ly/3LmCclv"}
   :unknown-upload-error                        {:title   "Unknown error"
                                                 :details "Unknown error. Message: <%= message %>"}
   :version-invalid                             {:title   "Invalid version"
                                                 :details "version strings must consist solely of letters, numbers, dots, pluses, hyphens and underscores. See https://bit.ly/3Kf5KzX"}})

(defn- failure-tag->title
  [tag meta]
  (when-some [{:keys [title]} (get failure-details tag)]
    (comb/eval title meta)))

(defn- failure-tag->message
  [tag meta]
  (when-some [{:keys [details]} (get failure-details tag)]
    (comb/eval details meta)))

(defn- rfc-9457-response
  [status tag meta]
  (let [message (failure-tag->message tag meta)]
    {:status status
     :status-message (format "%s - %s"
                             (if (= 401 status)
                               "Unauthorized"
                               "Forbidden")
                             message)
     :headers {"content-type" "application/problem+json"}
     ;; Generate an RFC 9457 problem details response. This will be parsed on
     ;; the client by:
     ;; https://github.com/apache/maven-resolver/blob/master/maven-resolver-spi/src/main/java/org/eclipse/aether/spi/connector/transport/http/RFC9457/RFC9457Parser.java
     :body (json/encode
            {:type   "https://clojars.org/validation-error"
             :status status
             :title  (failure-tag->title tag meta)
             :detail message})}))

(defn- throw-invalid
  ([tag]
   (throw-invalid tag nil))
  ([tag meta]
   (throw-invalid tag meta nil))
  ([tag meta cause]
   (let [message (failure-tag->message tag meta)
         status (or (:status meta) 403)]
     ;; don't log again if we threw this exception before
     (when-not (:throw-invalid? meta)
       (log/audit *db* {:tag tag
                        :message message})
       (log/info {:status :failed
                  :message message}))
     (throw
      (ex-info message
               (merge {:report? false
                       :throw-invalid? true}
                      (rfc-9457-response status tag meta)
                      meta)
               cause)))))

(defn- check-group+project [db account group artifact]
  (try
    (jar-m/check-group+project db account group artifact)
    (catch Exception e
      (let [meta (ex-data e)]
        (throw-invalid (:error-tag meta) meta e)))))

(defn upload-request [db groupname artifact version timestamp-version session f]
  (with-account
    (fn [account]
      (log/with-context {:tag :upload
                         :group groupname
                         :artifact artifact
                         :version version
                         :timestamp-version timestamp-version
                         :username account}
        (when artifact
          ;; will throw if there are any issues
          (check-group+project db account groupname artifact))
        (let [upload-dir (find-upload-dir groupname artifact version timestamp-version session)]
          (f account upload-dir)
          ;; should we only do 201 if the file didn't already exist?
          (log/info {:status :success})
          {:status 201
           :headers {}
           :body nil})))))

(defn find-pom
  ^File [dir]
  (util/filter-some pom? (file-seq dir)))

(defn find-module
  ^File [dir]
  (util/filter-some module? (file-seq dir)))

(defn- match-file-name
  [match ^File f]
  (let [name (.getName f)]
    (if (string? match)
      (= match name)
      (re-find match name))))

(defn find-artifacts
  ([dir]
   (find-artifacts dir true))
  ([dir remove-checksums?]
   (let [tx (comp
             (filter (fn [^File f] (.isFile f)))
             (remove (partial match-file-name metadata-edn)))]
     (into []
           (if remove-checksums?
             (comp tx
                   (remove (partial match-file-name #".sha1$"))
                   (remove (partial match-file-name #".md5$")))
             tx)
           (file-seq dir)))))

(defn- validate-regex
  [x re failure-tag]
  (when-not (re-matches re x)
    (throw-invalid failure-tag {:value x
                                :regex re})))

(defn- validate-pom-entry [pom-data key value]
  (let [pom-value (key pom-data)]
    (when-not (= pom-value value)
      (throw-invalid
       (keyword (str "pom-file-mismatch-" (name key)))
       {:pom       pom-data
        :pom-value pom-value
        :value     value}))))

(defn- validate-pom-license
  [pom]
  (when (empty? (:licenses pom))
    (throw-invalid :pom-file-missing-license)))

(defn- validate-pom-dpendendencies
  [{:as _pom :keys [dependencies]} version]
  (when (some #(maven/latest-metaversion-version? (:version %)) dependencies)
    (throw-invalid :pom-file-latest-metaversion-dependency))
  (when (some #(maven/range-version? (:version %)) dependencies)
    (throw-invalid :pom-file-range-dependency))
  (when (and (not (maven/snapshot-version? version))
             (some #(maven/snapshot-version? (:version %)) dependencies))
    (throw-invalid :pom-file-snapshot-dependency)))

(defn- validate-pom [pom group name version]
  (validate-pom-entry pom :group group)
  (validate-pom-entry pom :name name)
  (validate-pom-entry pom :version version)
  (validate-pom-license pom)
  (validate-pom-dpendendencies pom version))

(defn- validate-module-entry
  "Validates a key in a Gradle module"
  [module ks expected]
  (let [actual (get-in module ks)]
    (when-not (= actual expected)
      (throw-invalid
       (keyword (str "gradle-module-mismatch-" (name (peek ks))))
       {:module-value actual
        :value        expected}))))

(defn- validate-module-dpendendencies
  [module version]
  (let [dep-versions (gradle/dependency-versions module)]
    (when (some gradle/latest-metaversion-version? dep-versions)
      (throw-invalid :gradle-module-latest-metaversion-dependency))
    (when (some gradle/range-version? dep-versions)
      (throw-invalid :gradle-module-range-dependency))
    (when (and (not (maven/snapshot-version? version))
               (some maven/snapshot-version? dep-versions))
      (throw-invalid :gradle-module-snapshot-dependency))))

(defn- validate-module [module group name version]
  (validate-module-entry module [:component :group] group)
  (validate-module-entry module [:component :module] name)
  (validate-module-entry module [:component :version] version)
  (validate-module-dpendendencies module version))

(defn assert-non-redeploy [db group-id artifact-id version]
  (when (and (not (maven/snapshot-version? version))
             (jar-m/find-jar db group-id artifact-id version))
    (throw-invalid :redeploy-non-snapshot)))

(defn assert-non-versioned-file-overwrite
  "Prevents sending the same versioned file (jar, module, pom, or their
  checksums/signatures) more than once to the same upload dir. This prevents
  redeploying the same version shortly after it was first deployed. This is
  needed since we don't store the upload dir in the session, as http cookies
  are no longer stable across the same maven http-transport deploy session."
  [version ^File file]
  (when (and (not (maven/snapshot-version? version))
             (.exists file))
    (throw-invalid :redeploy-non-snapshot)))

(defn assert-non-central-shadow [group-id artifact-id]
  (when-not (maven/can-shadow-maven? group-id artifact-id)
    (when-let [ret (maven/exists-on-central?* group-id artifact-id)]
      (let [meta {:group-id group-id
                  :artifact-id artifact-id
                  ;; report both failures to reach central and shadow attempts to sentry
                  :report? true}]
        (if (= :failure ret)
          (throw-invalid :central-shadow-check-failure (assoc meta :status 503))
          (throw-invalid :central-shadow meta))))))

(defn validate-checksums [artifacts]
  (doseq [^File f artifacts]
    ;; verify that at least one type of checksum file exists
    (when (and (not (or (.exists (fu/checksum-file f :md5))
                        (.exists (fu/checksum-file f :sha1))))
               ;; Aether by default no longer checksums signature files, so we don't
               ;; throw if it is missing
               (not (match-file-name #"\.asc$" f))
               ;; Same for SSH signed files
               (not (match-file-name #"\.sig$" f)))
      (throw-invalid :file-missing-checksum
                     {:file     f
                      :filename (.getName f)}))
    ;; verify provided checksums are valid
    (doseq [type [:md5 :sha1]]
      (when (not (fu/valid-checksum-file? f type false))
        (throw-invalid :file-invalid-checksum
                       {:checksum-type (name type)
                        :file          f
                        :filename      (.getName f)})))))

(defn- assert-signatures
  [signature-type suffix other-signature-suffixes artifacts]
  ;; if any signatures exist, require them for every artifact
  (let [suffix-matcher (partial match-file-name (re-pattern (format "\\%s$" suffix)))
        other-suffixes-matcher (apply some-fn (mapv #(partial match-file-name (re-pattern (format "\\%s$" %))) other-signature-suffixes))]
    (when (some suffix-matcher artifacts)
      (doseq [^File f artifacts
              :when (not (suffix-matcher f))
              :when (not (other-suffixes-matcher f))
              :when (not (.exists (io/file (str (.getAbsolutePath f) suffix))))]
        (throw-invalid :file-missing-signature
                       {:file           f
                        :filename       (.getName f)
                        :signature-type signature-type})))))

(defn- revoke-leaked-token
  [db event-emitter location {:keys [group name version]} token]
  (when-some [{:as db-token :keys [id disabled user_id]}
              (deploy-token-m/find-token-by-value db token)]
    (when-not disabled
      (deploy-token-m/disable-deploy-token db id))
    (event/emit event-emitter :token-found-in-deploy
                {:user-id         user_id
                 :token-name      (:name db-token)
                 :token-disabled? disabled
                 :location        location
                 :group           group
                 :artifact        name
                 :version         version})))

(defn- assert-no-credentials
  [db event-emitter metadata artifacts]
  (doseq [^File f artifacts]
    (when-some [{:keys [entry credential-type tokens]} (credential-scan/scan-artifact f)]
      (let [location (if entry
                       (format "%s in %s" entry (.getName f))
                       (.getName f))]
        (run! (partial revoke-leaked-token db event-emitter location metadata) tokens)
        (throw-invalid (keyword (str "file-contains-" (name credential-type)))
                       {:filename (.getName f)
                        :location location})))))

(defn- validate-jar-name+version
  [name version]
  ;; We're on purpose *at least* as restrictive as the recommendations on
  ;; https://maven.apache.org/guides/mini/guide-naming-conventions.html
  ;; If you want loosen these please include in your proposal the
  ;; ramifications on usability, security and compatibility with filesystems,
  ;; OSes, URLs and tools.
  (validate-regex name maven/group+jar-name-regex :project-name-invalid)

  ;; Maven's pretty accepting of version numbers, but so far in 2.5 years
  ;; bar one broken non-ascii exception only these characters have been used.
  ;; Even if we manage to support obscure characters some filesystems do not
  ;; and some tools fail to escape URLs properly.  So to keep things nice and
  ;; compatible for everyone let's lock it down.
  (validate-regex version maven/version-regex :version-invalid))

(defn validate-deploy [db event-emitter dir pom module {:as metadata :keys [group name version]}]
  (validate-jar-name+version name version)
  (when module
    (validate-module module group name version))
  (validate-pom pom group name version)
  (assert-non-redeploy db group name version)
  (assert-non-central-shadow group name)

  (let [artifacts (find-artifacts dir)]
    (validate-checksums artifacts)
    (assert-no-credentials db event-emitter metadata artifacts)
    (let [files-sans-metadata (remove (partial match-file-name "maven-metadata.xml") artifacts)]
      (assert-signatures "GPG" ".asc" #{".sig"} files-sans-metadata)
      (assert-signatures "SSH" ".sig" #{".asc"} files-sans-metadata))))

(defmacro profile [meta & body]
  `(let [start# (System/currentTimeMillis)]
     ~@body
     (prn (assoc ~meta :time (- (System/currentTimeMillis) start#)))))

(defn- maybe-consume-single-use-token
  [db session]
  (let [token (token-from-session session)]
    (when (= "yes" (:single_use token))
      (deploy-token-m/consume-deploy-token db (:id token)))))

(defn- gen-repo-paths
  [{:as _version-data :keys [group-path name version]}]
  (let [parts (conj (str/split group-path #"/")
                    name version)]
    (reduce
     (fn [acc part]
       (conj acc
             (if (str/blank? (peek acc))
               part
               (format "%s/%s" (peek acc) part))))
     [""]
     parts)))

(defn- emit-deploy-events
  [db event-emitter {:as version-data :keys [group]}]
  (doseq [path (gen-repo-paths version-data)]
    (event/emit event-emitter :repo-path-changed {:path path}))
  (doseq [user (permission-m/group-active-users db group)]
    (event/emit event-emitter :version-deployed (assoc version-data :user user))))

(defn- finalize-deploy
  [storage db event-emitter search session account ^File dir]
  (if-let [pom-file (find-pom dir)]
    (let [pom (try
                (maven/pom-to-map pom-file)
                (catch Exception e
                  (throw-invalid :pom-file-invalid
                                 {:file    pom-file
                                  :message (.getMessage e)}
                                 e)))

          module-file (find-module dir)
          module (try
                   (when module-file
                     (gradle/module-to-map module-file))
                   (catch Exception e
                     (throw-invalid :gradle-module-invalid
                                    {:file    module-file
                                     :message (.getMessage e)})))

          {:keys [group group-path name version] :as posted-metadata}
          (read-metadata dir)

          md-file (io/file dir group-path name "maven-metadata.xml")]
      (log/with-context {:version version}
        ;; since we trigger on maven-metadata.xml, we don't actually
        ;; have the sums for it because they are uploaded *after* the
        ;; metadata file itself. This means that it's possible for a
        ;; corrupted file to slip through, so we try to parse it
        (try
          (maven/read-metadata md-file)
          (catch Exception e
            (throw-invalid :maven-metadata-file-invalid
                           {:file    md-file
                            :message (.getMessage e)}
                           e)))

        ;; If that succeeds, we create checksums for it
        (fu/create-checksum-file md-file :md5)
        (fu/create-checksum-file md-file :sha1)

        (validate-deploy db event-emitter dir pom module posted-metadata)
        (run! #(storage/write-artifact
                storage
                (fu/subpath (.getAbsolutePath dir) (.getAbsolutePath ^File %)) %)
              (->> (file-seq dir)
                   (remove (fn [^File f] (.isDirectory f)))
                   (remove #(some #{(.getName ^File %)} [metadata-edn]))))

        (jar-m/add-jar db account pom)
        (maybe-consume-single-use-token db session)
        (log/audit db {:tag :deployed})
        (log/info {:tag :deploy-finalized})
        (future
          (search/index! search (jar-m/find-jar db group name version))
          (log/info {:tag :deploy-indexed}))
        (spit (io/file dir ".finalized") "")
        (emit-deploy-events db event-emitter (assoc posted-metadata :deployer-username account))))
    (throw-invalid :pom-file-missing)))

(defn- deploy-finalized? [dir]
  (.exists (io/file dir ".finalized")))

(defn- deploy-post-finalized-file [storage ^File tmp-repo ^File file]
  (storage/write-artifact storage
                          (fu/subpath (.getAbsolutePath tmp-repo) (.getAbsolutePath file)) file))

(defn- token-session-matches-group-artifact?
  [session group artifact]
  (let [{:as token :keys [group_name jar_name]} (token-from-session session)]
    (or
     ;; not a token request
     (nil? token)

     ;; token has no scope
     (and (nil? group_name)
          (nil? jar_name))

     ;; token is scoped to this group/artifact
     (and (= group group_name)
          (= artifact jar_name))

     ;; token is only group scoped and matches
     (and (nil? jar_name)
          (= group group_name)))))

(defn- maybe-assert-token-matches-group+artifact
  [session group artifact]
  (when-not (token-session-matches-group-artifact? session group artifact)
    (throw-invalid
     :token-scope-mismatch
     {:group group
      :artifact artifact})))

(defn- maybe-assert-single-use-token-unused
  [session upload-dir]
  (let [token (token-from-session session)]
    ;; We are starting a new upload with a used token. We can't blindly reject
    ;; all used token requests since we may get legitimate upload requests after
    ;; the deploy is finalized
    (when (and (= "used" (:single_use token))
               (nil? (:token-id (read-metadata upload-dir))))
      (throw-invalid :token-single-use-used))))

(defn- maybe-assert-user-has-mfa-enabled
  [db account groupname]
  (let [group-settings (group-setting-m/get-group-settings db groupname)]
    (when (and (:require_mfa_to_deploy group-settings)
               (not (user-m/user-has-mfa? db account)))
      (throw-invalid :group-requires-mfa
                     {:group groupname
                      :username account}))))

(defn- handle-versioned-upload [storage db body session group artifact version filename]
  (let [groupname (fu/path->group group)
        timestamp-version (when (maven/snapshot-version? version) (maven/snapshot-timestamp-version filename))]
    (upload-request
     db
     groupname
     artifact
     version
     timestamp-version
     session
     (fn [account upload-dir]
       (maybe-assert-token-matches-group+artifact session groupname artifact)
       (maybe-assert-single-use-token-unused session upload-dir)
       (maybe-assert-user-has-mfa-enabled db account groupname)
       (write-metadata session upload-dir groupname group artifact version timestamp-version)
       (let [file (io/file upload-dir group artifact version filename)]
         (assert-non-versioned-file-overwrite version file)
         (try-save-to-file file body)
         (when (deploy-finalized? upload-dir)
           ;; a deploy should never get this far with a bad group,
           ;; but since this includes the group authorization check,
           ;; we do it here just in case. Will throw if there are any
           ;; issues.
           (check-group+project db account groupname artifact)
           (deploy-post-finalized-file storage upload-dir file)))))))

;; web handlers
(defn routes [storage db event-emitter search]
  (compojure/routes
   (PUT ["/:group/:artifact/:file"
         :group #".+" :artifact #"[^/]+" :file #"maven-metadata\.xml[^/]*"]
        {body :body session :session {:keys [group artifact file]} :params}
        (binding [*db* db]
          (if (maven/snapshot-version? artifact)
            ;; SNAPSHOT metadata will hit this route, but should be
            ;; treated as a versioned file upload.
            ;; See: https://github.com/clojars/clojars-web/issues/319
            (let [version artifact
                  group-parts (str/split group #"/")
                  group (str/join "/" (butlast group-parts))
                  artifact (last group-parts)]
              (handle-versioned-upload storage db body session group artifact version file))
            (if (re-find #"maven-metadata\.xml$" file)
              ;; ignore metadata sums, since we'll recreate those when
              ;; the deploy is finalizied
              (let [groupname (fu/path->group group)]
                (upload-request
                 db
                 groupname
                 artifact
                 nil
                 nil
                 session
                 (fn [account upload-dir]
                   (let [file (io/file upload-dir group artifact file)
                         existing-sum (when (.exists file) (fu/checksum file :sha1))]
                     (try-save-to-file file body)
                     ;; only finalize if we haven't already or the
                     ;; maven-metadata.xml file doesn't match the one
                     ;; we already have
                     ;; https://github.com/clojars/clojars-web/issues/640
                     (when-not (or (deploy-finalized? upload-dir)
                                   (= (fu/checksum file :sha1) existing-sum))
                       (try
                         (finalize-deploy storage db event-emitter search
                                          session account upload-dir)
                         (catch Exception e
                           (log/error {:tag   :upload-exception
                                       :error e})
                           (throw-invalid
                            :unknown-upload-error
                            (merge
                             {:account  account
                              :group    group
                              :artifact artifact
                              :message  (.getMessage e)
                              ;; This will cause exceptions that /aren't/ from a
                              ;; throw-* call to be reported to sentry, etc
                              ;; since the data for those will have :report?
                              ;; false
                              :report?  true
                              :status   500}
                             (ex-data e))
                            e))))))))
              {:status 201
               :headers {}
               :body nil}))))
   (PUT ["/:group/:artifact/:version/:filename"
         :group #"[^\.]+" :artifact #"[^/]+" :version #"[^/]+"
         :filename #"[^/]+(\.pom|\.jar|\.sha1|\.md5|\.asc|\.module|\.sig)$"]
        {body :body session :session {:keys [group artifact version filename]} :params}
        (binding [*db* db]
          (handle-versioned-upload storage db body session group artifact version filename)))
   (PUT "*" _ {:status 400 :headers {}})
   (not-found "Page not found")))

(defn wrap-file [app dir]
  (fn [req]
    (if-not (= :get (:request-method req))
      (app req)
      (let [path (codec/url-decode (:path-info req))]
        (or (response/file-response path {:root dir})
            (app req))))))

(defn wrap-reject-double-dot [f]
  (fn [req]
    ;; Decode to catch encoded variants as well
    (if (re-find #"\.\." (codec/url-decode (:uri req)))
      {:status 400 :headers {}}
      (f req))))

(defn wrap-reject-non-token [f db]
  (fn [req]
    (if (auth/unauthed-or-token-request? req)
      (f req)
      (let [{:keys [username]} (auth/parse-authorization-header (get-in req [:headers "authorization"]))
            message (failure-tag->message :password-not-token nil)]
        (log/audit db {:tag :deploy-password-rejection
                       :message message
                       :username username})
        (log/info {:tag :deploy-password-rejection
                   :username username})
        (rfc-9457-response 401 :password-not-token nil)))))

(defn wrap-exceptions [app reporter]
  (fn [req]
    (let [request-id (log/trace-id)]
      (try
        (log/with-context {:trace-id request-id}
          (app req))
        (catch Exception e
          (report-error reporter e nil request-id)
          (let [data (ex-data e)]
            {:status (or (:status data) 403)
             :status-message (:status-message data)
             :headers (:headers data)
             :body (or (:body data)
                       (.getMessage e))}))))))
