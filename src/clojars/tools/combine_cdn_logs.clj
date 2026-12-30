(ns clojars.tools.combine-cdn-logs
  (:gen-class)
  (:require
   [clojars.s3 :as s3]
   [clojure.java.io :as io])
  (:import
   (java.io
    FileOutputStream
    InputStream)))

(set! *warn-on-reflection* true)

;; downloads and combines cdn log files from s3 for the
;; given date, then uploads the combined file to s3 bucket

(def domap (comp dorun map))

(defn -main [& args]
  (if (not= 4 (count args))
    (println "Usage: s3-log-bucket log-prefix date output-file")
    (let [[s3-bucket log-prefix date output-file] args

          date         (apply format "%s-%s-%s"
                              (rest (re-find #"(\d{4})(\d{2})(\d{2})" date)))
          dest-file    (io/file output-file)
          s3           (s3/s3-client s3-bucket)
          s3-log-files (s3/list-object-keys s3 (str log-prefix date))]
      (with-open [fos (FileOutputStream. dest-file)]
        ;; download and combine s3 logs
        (domap #(with-open [^InputStream in (s3/get-object-stream s3 %)]
                  (io/copy in fos))
               s3-log-files)))))

