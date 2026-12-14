(ns formwork.nrepl
  "A minimal nREPL client for attached evaluation (docs/nrepl-design.md, R0 and R7).

   It speaks the base protocol only: describe, clone, eval, interrupt, close, ls-sessions. It
   assumes no middleware beyond nREPL's own, and works with nREPL 1.x, Babashka's server and
   servers with cider-nrepl alike.

   Everything it reads is bounded:
     - a reader thread parses the server's bencode into whole messages: nesting depth, items per
       list or map, integers and the bytes kept per string are capped. A longer string is cut
       (its excess bytes are read and dropped) and the message says which fields were cut;
       anything else outside the bounds ends the connection;
     - at most `:queue` messages wait; then the reader stops reading and TCP holds the server
       back;
     - the caller waits on that queue with its own deadlines, so a server that stalls in the
       middle of a message cannot hold it.

   Each request carries an id of its own (a random prefix per connection and a counter), and
   only replies with that id are taken as its answer. Replies to other ids are counted and
   dropped.

   It never signals, stops or restarts the server's process, and it interrupts only an
   evaluation it sent itself. An acknowledged interrupt is the server's statement, not proof that
   the code stopped."
  (:require [clojure.string :as str])
  (:import [java.io BufferedInputStream BufferedOutputStream InputStream OutputStream]
           [java.net InetSocketAddress Socket]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(def limits
  {:string-bytes (* 256 1024)     ; kept per string; the rest is read and dropped
   :skip-bytes (* 64 1024 1024)   ; dropped per message before the connection is given up
   :items 10000                   ; per list or map
   :message-bytes (* 1024 1024)   ; kept per message; more ends the connection. Every value costs
                                  ; :value-cost on top of its string's bytes, so that a message of
                                  ; many small values (empty strings, numbers, lists) is bounded too
   :value-cost 32
   :depth 16
   :queue 1024
   :replies 1000                  ; per request, before it is given up
   :values 100                    ; per evaluated form, before the evaluation is interrupted
   :statuses 64})                 ; distinct statuses kept per request

;; ------------------------------------------------------------------ bencode

(defn- fail [kind msg] (throw (ex-info msg {::kind kind})))

(defn- read-byte
  "The next byte; at the end of the stream :closed before a message starts, :truncated inside."
  [^InputStream in started?]
  (let [b (.read in)]
    (if (neg? b) (fail (if started? :truncated :closed) "the connection closed") b)))

(defn- read-digits
  "Digits up to `end` (a char code), at most `n` of them, with a leading minus when `signed?`."
  [^InputStream in first-byte end n signed?]
  (loop [b first-byte acc (StringBuilder.)]
    (cond
      (= b end) (if (or (zero? (.length acc)) (= "-" (str acc)))
                  (fail :malformed "an empty number")
                  (str acc))
      (>= (.length acc) n) (fail :malformed "a number too long")
      (or (<= 48 b 57) (and signed? (= b 45) (zero? (.length acc))))
      (recur (read-byte in true) (.append acc (char b)))
      :else (fail :malformed (str "an unexpected byte " b " in a number")))))

(defn- skip-bytes! [^InputStream in n]
  (loop [left (long n)]
    (when (pos? left)
      (let [s (.skip in left)]
        (if (pos? s)
          (recur (- left s))
          (do (read-byte in true) (recur (dec left))))))))

(defn- read-string-bytes
  "A byte string of declared length `n`: [text cut?]. `skipped` counts the bytes dropped (slot 0)
   and kept (slot 1) in this message."
  [^InputStream in n ^longs skipped lim]
  (let [keep-n (min n (:string-bytes lim))
        _ (aset skipped 1 (+ (aget skipped 1) keep-n))
        _ (when (> (aget skipped 1) (:message-bytes lim (:message-bytes limits))) (fail :too-large "a message too large to keep"))
        bs (.readNBytes in (int keep-n))]
    (when (< (alength bs) keep-n) (fail :truncated "the connection closed inside a string"))
    (when (> n keep-n)
      (aset skipped 0 (+ (aget skipped 0) (- n keep-n)))
      (when (> (aget skipped 0) (:skip-bytes lim)) (fail :too-large "a message too large to read"))
      (skip-bytes! in (- n keep-n)))
    [(String. ^bytes bs "UTF-8") (> n keep-n)]))

(defn- read-value
  "One bencode value whose first byte is `b`. Strings are decoded as UTF-8. A map's keys must be
   strings; a map records the keys of string values that were cut under ::cut."
  [^InputStream in b depth ^longs skipped lim]
  (when (> depth (:depth lim)) (fail :too-large "nested too deeply"))
  (aset skipped 1 (+ (aget skipped 1) (long (:value-cost lim 32))))
  (when (> (aget skipped 1) (:message-bytes lim (:message-bytes limits))) (fail :too-large "a message too large to keep"))
  (case (int b)
    100                                 ; d
    (loop [m (transient {}) n 0 cut []]
      (let [kb (read-byte in true)]
        (if (= kb 101)
          (cond-> (persistent! m) (seq cut) (assoc ::cut (set cut)))
          (do
            (when (>= n (:items lim)) (fail :too-large "too many entries"))
            (when-not (<= 48 kb 57) (fail :malformed "a map key that is not a string"))
            (let [kn (parse-long (read-digits in kb 58 10 false))
                  _ (when (> kn 256) (fail :malformed "a map key too long"))
                  [k _] (read-string-bytes in kn skipped (assoc lim :string-bytes 256))
                  vb (read-byte in true)
                  v (read-value in vb (inc depth) skipped lim)
                  [v c?] (if (and (vector? v) (= ::str (first v))) [(second v) (nth v 2)] [v false])]
              (recur (assoc! m k v) (inc n) (cond-> cut c? (conj k))))))))
    108                                 ; l
    (loop [xs (transient []) n 0]
      (let [xb (read-byte in true)]
        (if (= xb 101)
          (persistent! xs)
          (do
            (when (>= n (:items lim)) (fail :too-large "too many items"))
            (let [v (read-value in xb (inc depth) skipped lim)]
              (recur (conj! xs (if (and (vector? v) (= ::str (first v))) (second v) v)) (inc n)))))))
    105                                 ; i
    (parse-long (read-digits in (read-byte in true) 101 20 true))
    (if (<= 48 b 57)
      (let [[s cut?] (read-string-bytes in (parse-long (read-digits in b 58 10 false)) skipped lim)]
        [::str s cut?])
      (fail :malformed (str "an unexpected byte " b)))))

(defn read-message
  "Reads one message (a bencode map) from `in`, within `lim` (default `limits`). Throws ex-info
   with ::kind :closed (the stream ended between messages), :truncated, :malformed or :too-large."
  ([in] (read-message in limits))
  ([^InputStream in lim]
   (let [b (read-byte in false)
         skipped (long-array 2)
         v (read-value in b 0 skipped lim)]
     (if (map? v) v (fail :malformed "a message that is not a map")))))

(defn- write-value [^OutputStream out v]
  (let [w (fn [^String s] (.write out (.getBytes s "UTF-8")))]
    (cond
      (or (string? v) (keyword? v) (symbol? v))
      (let [bs (.getBytes (if (keyword? v) (subs (str v) 1) (str v)) "UTF-8")]
        (w (str (alength bs) ":")) (.write out bs))
      (integer? v) (w (str "i" v "e"))
      (boolean? v) (w (str "i" (if v 1 0) "e"))
      (map? v) (do (w "d")
                   (doseq [[k x] (sort-by (comp str key) v)] (write-value out (if (keyword? k) (subs (str k) 1) (str k))) (write-value out x))
                   (w "e"))
      (sequential? v) (do (w "l") (run! #(write-value out %) v) (w "e"))
      :else (throw (ex-info (str "cannot encode " (type v)) {})))))

(defn encode
  "The bencode bytes of `v` (maps, sequences, strings, integers, booleans)."
  ^bytes [v]
  (let [bo (java.io.ByteArrayOutputStream.)] (write-value bo v) (.toByteArray bo)))

;; ------------------------------------------------------------------ connection

(defn- hex8 [] (format "%08x" (.nextInt (java.security.SecureRandom.))))

(def ^:private quickack
  "Linux's TCP_QUICKACK, when this Java offers it."
  (try (eval 'jdk.net.ExtendedSocketOptions/TCP_QUICKACK) (catch Throwable _ nil)))

(defn- quickack!
  "Acknowledges received data at once (Linux; elsewhere nothing). An nREPL server writes a
   reply's messages one by one, and with Nagle's algorithm on its side a delayed acknowledgement
   from here held each evaluation's last message back for about 40 ms. Linux falls back to
   delayed acknowledgements after each exchange, so this is set after every send and receive."
  [^Socket s]
  (when quickack
    (try (.setOption s ^java.net.SocketOption quickack true) (catch Throwable _ nil))))

(defn connect
  "Connects to `host`:`port` within `connect-ms` and starts the reader thread. Returns the
   connection: {:socket :local-port :queue …}. Throws on failure (the caller decides what it
   means)."
  [host port {:keys [connect-ms lim] :or {connect-ms 2000 lim limits}}]
  (let [s (Socket.)]
    (try
      (.connect s (InetSocketAddress. ^String host (int port)) (int connect-ms))
      (.setTcpNoDelay s true)
      (catch Throwable e (try (.close s) (catch Throwable _ nil)) (throw e)))
    (let [q (LinkedBlockingQueue. (int (:queue lim)))
          in (BufferedInputStream. (.getInputStream s) 65536)
          reader (Thread.
                  (fn []
                    (try
                      (loop [] (let [m (read-message in lim)] (quickack! s) (.put q m)) (recur))
                      (catch Throwable e
                        (try (.put q {::error (or (::kind (ex-data e)) :closed) ::detail (ex-message e)})
                             (catch Throwable _ nil))))))]
      (.setDaemon reader true)
      (.setName reader "formwork-nrepl-reader")
      (.start reader)
      {:socket s
       :local-port (.getLocalPort s)
       :out (BufferedOutputStream. (.getOutputStream s))
       :queue q
       :prefix (str "fw" (hex8))
       :counter (atom 0)
       :ignored (atom 0)
       :broken (atom nil)})))

(defn close!
  "Closes the connection; the reader thread ends with it."
  [conn]
  (try (.close ^Socket (:socket conn)) (catch Throwable _ nil)))

(defn next-id [conn] (str (:prefix conn) "-" (swap! (:counter conn) inc)))

(defn send!
  "Sends `msg` (a map with string keys) with a new id; returns the id. Throws when the
   connection is broken (ex-info ::kind :lost)."
  [conn msg]
  (let [id (or (get msg "id") (next-id conn))
        ^OutputStream out (:out conn)]
    (try
      (.write out (encode (assoc msg "id" id)))
      (.flush out)
      (quickack! (:socket conn))
      id
      (catch Throwable e
        (reset! (:broken conn) :lost)
        (throw (ex-info (str "sending failed: " (ex-message e)) {::kind :lost}))))))

(defn now-ms ^long [] (quot (System/nanoTime) 1000000))

(defn poll!
  "The next message within `ms` milliseconds, or nil. A broken connection gives
   {::error kind}, and keeps giving it."
  [conn ms]
  (if-let [e @(:broken conn)]
    {::error e}
    (let [m (.poll ^LinkedBlockingQueue (:queue conn) (long (max 0 ms)) TimeUnit/MILLISECONDS)]
      (when (::error m) (reset! (:broken conn) (::error m)))
      m)))

(defn statuses [msg] (set (map str (let [s (get msg "status")] (if (sequential? s) s (when s [s]))))))

(defn request!
  "Sends `msg` and collects the replies with its id until one has status \"done\", or until
   `deadline` (a now-ms value). Returns {:id :replies [...] :done? bool :error kind-or-nil}."
  [conn msg deadline]
  (let [id (send! conn msg)]
    (loop [replies []]
      (let [left (- deadline (now-ms))]
        (if (neg? left)
          {:id id :replies replies :done? false}
          (let [m (poll! conn (min left 250))]
            (cond
              (nil? m) (recur replies)
              (::error m) {:id id :replies replies :done? false :error (::error m)}
              (not= id (get m "id")) (do (swap! (:ignored conn) inc) (recur replies))
              (contains? (statuses m) "done") {:id id :replies (conj replies m) :done? true}
              (>= (count replies) (:replies limits)) {:id id :replies replies :done? false :error :too-large}
              :else (recur (conj replies m)))))))))

(defn describe
  "The server's operations and versions: {:ops #{...} :versions {\"nrepl\" \"1.5.1\" ...}}, or
   {:error ...}."
  [conn deadline]
  (let [r (request! conn {"op" "describe"} deadline)
        m (first (filter #(contains? % "ops") (:replies r)))]
    (if (and (:done? r) m)
      {:ops (set (keys (get m "ops")))
       :versions (into {} (for [[k v] (get m "versions") :when (map? v)]
                            [k (or (get v "version-string")
                                   (str/join "." (keep #(get v %) ["major" "minor" "incremental"])))]))}
      {:error (or (:error r) :no-answer)})))

(defn clone!
  "A new session of formwork's own: its id, or nil."
  [conn deadline]
  (let [r (request! conn {"op" "clone"} deadline)]
    (some #(get % "new-session") (:replies r))))

(defn close-session!
  "Closes session `sid`: true when the server confirmed it."
  [conn sid deadline]
  (let [r (request! conn {"op" "close" "session" sid} deadline)]
    (boolean (and (:done? r) (some #(contains? (statuses %) "session-closed") (:replies r))))))

(defn ls-sessions
  "The ids of the server's sessions, or nil when it did not answer."
  [conn deadline]
  (let [r (request! conn {"op" "ls-sessions"} deadline)]
    (when (:done? r) (some #(when-let [s (get % "sessions")] (set s)) (:replies r)))))

(def print-options
  "Bounds on printed values, applied by servers with nREPL's print middleware (nREPL 0.8 and
   later: the options apply only with a printer named); formwork bounds what it keeps in any
   case."
  {"nrepl.middleware.print/print" "nrepl.util.print/pr"
   "nrepl.middleware.print/options" {"print-length" 100 "print-level" 10}
   "nrepl.middleware.print/quota" 3000})

(defn evaluate!
  "Evaluates one form `code` in session `sid` (namespace `ns` when given) and follows it to its
   end or to `deadline`. Output beyond `out-cap` characters (out and err together) and values
   beyond `value-cap` are not kept; reaching `out-cap` interrupts the evaluation. At the deadline
   (or the cap) it sends `interrupt` for this evaluation only, when the server offers it, and
   waits up to `grace-ms` more for the evaluation's end.

   Returns {:outcome o :values [...] :out s :err s :ex .. :root-ex .. :cut #{} :interrupt ...}
   with o one of
     :completed    the server said done, without an error
     :exception    the server said eval-error
     :interrupted  the server ended the evaluation after formwork's interrupt
     :unconfirmed  no end within the deadline and the grace period
     :lost         the connection broke, or an answer could not be read
     :error        the server refused the request (an unknown namespace or session …)"
  [conn {:keys [sid code ns deadline grace-ms out-cap value-cap interrupt?]
         :or {grace-ms 6000 out-cap 12000 value-cap 3000 interrupt? true}}]
  (let [id (send! conn (cond-> (merge {"op" "eval" "code" code "session" sid} print-options)
                         ns (assoc "ns" ns)))
        out (StringBuilder.) err (StringBuilder.)
        room (fn [] (- out-cap (+ (.length out) (.length err))))]
    (loop [st {:values [] :cut #{} :statuses #{} :interrupt nil :grace-until nil}]
      (let [now (now-ms)
            reason (cond (:interrupt st) nil
                         (>= now deadline) :deadline
                         (contains? (:cut st) :output) :output
                         (contains? (:cut st) :values) :output)]
        (if reason
          ;; time is up, or the output cap was reached: interrupt our own evaluation, once
          (if (not interrupt?)
            (assoc st :outcome :unconfirmed :interrupt {:reason reason :sent? false} :out (str out) :err (str err))
            (let [iid (try (send! conn {"op" "interrupt" "session" sid "interrupt-id" id}) (catch Exception _ nil))]
              (if iid
                (recur (assoc st :interrupt {:reason reason :sent? true :id iid :statuses #{}} :grace-until (+ now grace-ms)))
                (assoc st :outcome :lost :interrupt {:reason reason :sent? false} :out (str out) :err (str err)))))
          (let [until (or (:grace-until st) deadline)
                left (- until now)]
            (if (and (:grace-until st) (neg? left))
              (assoc st :outcome :unconfirmed :out (str out) :err (str err))
              (let [m (poll! conn (min (max left 0) 250))
                    mid (get m "id")]
                (cond
                  (nil? m) (recur st)
                  (::error m) (assoc st :outcome :lost :out (str out) :err (str err) :error (::error m))
                  (and (:interrupt st) (= mid (get-in st [:interrupt :id])))
                  (recur (update-in st [:interrupt :statuses] into (statuses m)))
                  (not= id mid) (do (swap! (:ignored conn) inc) (recur st))
                  :else
                  (let [ss (statuses m)
                        add (fn [^StringBuilder sb s]
                              (let [r (room)]
                                (when (pos? r) (.append sb (subs s 0 (min r (count s)))))
                                (when (> (count s) r) :output)))
                        cut-out (when-let [s (get m "out")] (add out (str s)))
                        cut-err (when-let [s (get m "err")] (add err (str s)))
                        v (get m "value")
                        cap (fn [x] (let [x (str x)] (if (> (count x) value-cap) (subs x 0 value-cap) x)))
                        room-for-value? (< (count (:values st)) (:values limits))
                        st (cond-> (update st :statuses (fn [s] (into s (take (max 0 (- (:statuses limits) (count s)))) ss)))
                             (or cut-out cut-err) (update :cut conj :output)
                             (and (some? v) room-for-value?) (update :values conj (cap v))
                             (and (some? v) (not room-for-value?)) (update :cut conj :values)
                             (or (and (some? v) (> (count (str v)) value-cap))
                                 (contains? (::cut m) "value")
                                 (contains? ss "nrepl.middleware.print/truncated")) (update :cut conj :value)
                             (contains? m "ex") (assoc :ex (cap (get m "ex")))
                             (contains? m "root-ex") (assoc :root-ex (cap (get m "root-ex")))
                             (contains? m "ns") (assoc :ns (let [n (str (get m "ns"))] (subs n 0 (min 200 (count n))))))]
                    (if (contains? ss "done")
                      (let [all (:statuses st)]
                        (assoc st :out (str out) :err (str err)
                               :outcome (cond
                                          (contains? all "interrupted") :interrupted
                                          (contains? all "eval-error") :exception
                                          (some all ["namespace-not-found" "unknown-session" "error" "unknown-op"]) :error
                                          ;; an interrupt that arrived after the end changes nothing
                                          :else :completed)))
                      (recur st))))))))))))
