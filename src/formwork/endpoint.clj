(ns formwork.endpoint
  "Who serves a TCP port, from the operating system's own tables (docs/nrepl-design.md, R0 D3).

   A runtime's header, a port file and whatever a server answers are claims. What the operating
   system says is checked here, for one known process and one known port; nothing searches the
   machine's processes or ports.

     Linux  /proc/net/tcp and tcp6 (the sockets: state, addresses, owner, inode) and
            /proc/PID/fd (which sockets the process holds), /proc/PID/cwd and cmdline.
     macOS  lsof for that process and that port only (-a -p PID -i TCP:PORT), and its working
            directory. Validated in CI before it is relied on (docs/attach.md).
     other  nothing: the caller refuses.

   `listener` answers: does process P hold the socket listening on PORT, on loopback only, owned
   by this user? `connection` answers, after the server has answered on a connection: does P
   hold the server side of *that* connection? A process of the same user can always do what this
   user can; these checks keep formwork from talking to the wrong process by mistake, they do
   not defend against the user's own processes."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(defn platform []
  (let [os (str/lower-case (System/getProperty "os.name"))]
    (cond (str/includes? os "linux") :linux
          (or (str/includes? os "mac") (str/includes? os "darwin")) :macos
          :else :other)))

(defn- read-text [f] (try (String. ^bytes (fs/read-all-bytes f) "UTF-8") (catch Exception _ nil)))

(defn start-of
  "The process's start time as an ISO-8601 string, or nil."
  [pid]
  (try (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) .info .startInstant (.orElse nil) str)
       (catch Exception _ nil)))

(defn alive? [pid]
  (try (boolean (some-> (java.lang.ProcessHandle/of (long pid)) (.orElse nil) .isAlive)) (catch Exception _ false)))

(defn- system-tool
  "A tool by its usual absolute path (formwork does not rely on the PATH for these)."
  [name]
  (or (some #(when (fs/executable? %) %) [(str "/usr/bin/" name) (str "/bin/" name) (str "/usr/sbin/" name)]) name))

(def ^:private uid*
  (delay (or (some->> (read-text "/proc/self/status") (re-find #"(?m)^Uid:\s+(\d+)") second parse-long)
             (some-> (try (p/shell {:out :string :err :discard :continue true} (system-tool "id") "-u") (catch Exception _ nil))
                     :out str/trim parse-long))))

(defn uid "This process's user id, or nil." [] @uid*)

;; ------------------------------------------------------------------ Linux

(defn- hex-port [s] (Long/parseLong (subs s (inc (str/last-index-of s ":"))) 16))
(defn- hex-addr [s] (subs s 0 (str/last-index-of s ":")))

(def ^:private loopback-hex
  #{"0100007F"                                  ; 127.0.0.1
    "00000000000000000000000001000000"          ; ::1
    "0000000000000000FFFF00000100007F"})        ; ::ffff:127.0.0.1

(defn- tcp-rows
  "The rows of /proc/net/tcp and tcp6 whose local port is `port`."
  [port]
  (for [f ["/proc/net/tcp" "/proc/net/tcp6"]
        :let [text (read-text f)]
        :when text
        line (rest (str/split-lines text))
        :let [cols (str/split (str/trim line) #"\s+")]
        :when (>= (count cols) 10)
        :let [lport (try (hex-port (cols 1)) (catch Exception _ -1))]
        :when (= port lport)]
    {:local (hex-addr (cols 1)) :remote (hex-addr (cols 2)) :rport (try (hex-port (cols 2)) (catch Exception _ -1))
     :state (cols 3) :uid (parse-long (cols 7)) :inode (parse-long (cols 9))}))

(defn- socket-inodes
  "The inodes of the sockets process `pid` holds open (readable for this user's processes only)."
  [pid]
  (try
    (set (keep #(try (some->> (str (fs/read-link %)) (re-matches #"socket:\[(\d+)\]") second parse-long)
                     (catch Exception _ nil))
               (fs/list-dir (str "/proc/" pid "/fd"))))
    (catch Exception _ nil)))

(defn- linux-listener [pid port]
  (let [rows (filter #(= "0A" (:state %)) (tcp-rows port))
        held (socket-inodes pid)]
    (cond
      (empty? rows) {:ok? false :reason :nothing-listens}
      (nil? held) {:ok? false :reason :process-unreadable}
      (some #(not= (uid) (:uid %)) rows) {:ok? false :reason :another-user}
      (some #(not (loopback-hex (:local %))) rows) {:ok? false :reason :not-loopback}
      (not-every? #(contains? held (:inode %)) rows) {:ok? false :reason :another-process}
      :else {:ok? true :sockets (mapv :inode rows)})))

(defn- linux-connection [pid port local-port]
  (let [rows (filter #(and (= "01" (:state %)) (= local-port (:rport %)) (loopback-hex (:remote %))) (tcp-rows port))
        held (socket-inodes pid)]
    (cond
      (not= 1 (count rows)) {:ok? false :reason :connection-not-found}
      (not= (uid) (:uid (first rows))) {:ok? false :reason :another-user}
      (not (contains? held (:inode (first rows)))) {:ok? false :reason :another-process}
      :else {:ok? true})))

(defn- linux-process [pid]
  (let [status (read-text (str "/proc/" pid "/status"))
        uid (some->> status (re-find #"(?m)^Uid:\s+(\d+)") second parse-long)
        cmd (some-> (read-text (str "/proc/" pid "/cmdline")) (str/replace "\u0000" " ") str/trim)]
    {:uid uid
     :cwd (try (str (fs/read-link (str "/proc/" pid "/cwd"))) (catch Exception _ nil))
     :command cmd}))

;; ------------------------------------------------------------------ macOS

(defn- lsof
  "lsof's -F output for `args`, as [{field value}] per file; nil when lsof is missing or fails."
  [& args]
  (let [bin (some #(when (fs/executable? %) %) ["/usr/sbin/lsof" "/usr/bin/lsof" "/bin/lsof"])]
    (when bin
      (let [r (try (apply p/shell {:out :string :err :discard :continue true :timeout 3000} bin args)
                   (catch Exception _ nil))]
        (when (and r (#{0 1} (:exit r)))
          ;; one record per file: lines starting with f begin a file
          (->> (str/split-lines (str (:out r)))
               (remove str/blank?)
               (reduce (fn [acc line]
                         (let [k (subs line 0 1) v (subs line 1)]
                           (cond (= "p" k) acc
                                 (= "f" k) (conj acc {"f" v})
                                 (seq acc) (conj (pop acc) (assoc (peek acc) k v))
                                 :else acc)))
                       [])))))))

(defn reads-a-terminal?
  "Is the standard input of process {:pid} a terminal? Linux: its descriptor in /proc; macOS: lsof
   of that one descriptor of that one process (no scanning). False when it cannot be told."
  [{:keys [pid]}]
  (try
    (cond
      (not (integer? pid)) false
      (fs/directory? "/proc/self/fd")
      (boolean (re-matches #"/dev/(pts/\d+|tty\w*)" (str (fs/read-link (str "/proc/" pid "/fd/0")))))
      :else
      (boolean (some #(some->> (get % "n") (re-matches #"/dev/(ttys\d+|pts/\d+|tty\w*)"))
                     (filter #(= "0" (get % "f")) (lsof "-a" "-p" (str pid) "-d" "0" "-Fn")))))
    (catch Exception _ false)))

(defn- mac-loopback? [host] (contains? #{"127.0.0.1" "[::1]" "localhost" "[::ffff:127.0.0.1]"} host))

(defn- split-endpoint [s]
  (let [i (str/last-index-of s ":")] (when i [(subs s 0 i) (parse-long (subs s (inc i)))])))

(defn- mac-listener [pid port]
  (let [files (lsof "-nP" "-a" "-p" (str pid) (str "-iTCP:" port) "-sTCP:LISTEN" "-Fn")]
    (cond
      (nil? files) {:ok? false :reason :lsof-failed}
      ;; lsof looks at this process only: nothing listening and another process listening
      ;; look the same, and formwork does not search further
      (empty? files) {:ok? false :reason :not-held}
      (some #(let [[h pt] (split-endpoint (get % "n" ""))] (or (not= port pt) (not (mac-loopback? h)))) files)
      {:ok? false :reason :not-loopback}
      :else {:ok? true :sockets (mapv #(get % "f") files)})))

(defn- mac-connection [pid port local-port]
  (let [files (lsof "-nP" "-a" "-p" (str pid) (str "-iTCP:" local-port) "-sTCP:ESTABLISHED" "-Fn")
        ours (filter #(let [[l r] (str/split (get % "n" "") #"->")
                            [lh lp] (some-> l split-endpoint)
                            [rh rp] (some-> r split-endpoint)]
                        (and (= port lp) (= local-port rp) (mac-loopback? lh) (mac-loopback? rh)))
                     files)]
    (cond
      (nil? files) {:ok? false :reason :lsof-failed}
      (not= 1 (count ours)) {:ok? false :reason :another-process}
      :else {:ok? true})))

(defn- mac-process [pid]
  (let [cwd (some #(get % "n") (lsof "-nP" "-a" "-p" (str pid) "-d" "cwd" "-Fn"))
        ps (fn [field] (some-> (try (p/shell {:out :string :err :discard :continue true} (system-tool "ps") "-o" (str field "=") "-p" (str pid))
                                    (catch Exception _ nil))
                               :out str/trim not-empty))]
    {:uid (some-> (ps "uid") parse-long) :cwd cwd :command (ps "command")}))

;; ------------------------------------------------------------------ API

(defn supported?
  "Can endpoints be verified on this system?"
  []
  (contains? #{:linux :macos} (platform)))

(defn process
  "What the operating system says of process `pid`: {:pid :start :uid :cwd :command}, or nil
   when it does not run."
  [pid]
  (when (alive? pid)
    (merge {:pid pid :start (start-of pid)}
           (case (platform) :linux (linux-process pid) :macos (mac-process pid) {}))))

(defn listener
  "Does process `pid` hold the socket that listens on `port`, on loopback only, owned by this
   user? {:ok? true :sockets [...]} or {:ok? false :reason kw}."
  [pid port]
  (case (platform)
    :linux (linux-listener pid port)
    :macos (mac-listener pid port)
    {:ok? false :reason :unsupported-system}))

(defn connection
  "After the server answered on the connection from `local-port`: does process `pid` hold the
   server side of it? {:ok? bool :reason kw}."
  [pid port local-port]
  (case (platform)
    :linux (linux-connection pid port local-port)
    :macos (mac-connection pid port local-port)
    {:ok? false :reason :unsupported-system}))

(def reasons
  {:nothing-listens "nothing listens on the port"
   :process-unreadable "the process's open files cannot be read (another user's process?)"
   :another-user "the socket belongs to another user"
   :not-loopback "the server listens on more than the loopback interface"
   :another-process "the port is served by another process than the runtime's"
   :not-held "the runtime's process does not listen on the port (nothing does, or another process does)"
   :connection-not-found "the server side of formwork's connection was not found"
   :lsof-failed "lsof did not answer"
   :unsupported-system "endpoints cannot be verified on this system"})
