(ns formwork.fake-nrepl
  "A scripted nREPL server inside the test process, for formwork.nrepl and formwork.attached
   tests. It listens on 127.0.0.1, so its listening and accepted sockets belong to this process:
   the operating system's identity checks pass for a grant naming this process."
  (:require [formwork.nrepl :as n])
  (:import [java.io BufferedInputStream OutputStream]
           [java.net InetAddress ServerSocket Socket]))

(defn basic
  "Answers describe, clone, close and ls-sessions like nREPL; `eval-fn` answers eval (a vector of
   replies, :close, or :silent). `ops` overrides the operations described."
  [eval-fn & [{:keys [ops] :or {ops ["describe" "clone" "close" "eval" "interrupt" "ls-sessions"]}}]]
  (let [sessions (atom #{})]
    (fn [msg]
      (case (get msg "op")
        "describe" [{"ops" (zipmap ops (repeat {})) "versions" {"nrepl" {"version-string" "fake"}} "status" ["done"]}]
        "clone" (let [s (str "fake-session-" (count @sessions))] (swap! sessions conj s) [{"new-session" s "status" ["done"]}])
        "close" (do (swap! sessions disj (get msg "session")) [{"status" ["done" "session-closed"]}])
        "ls-sessions" [{"sessions" (vec @sessions) "status" ["done"]}]
        "interrupt" [{"status" ["done" "interrupted"]}]
        "eval" (eval-fn msg)
        [{"status" ["done" "unknown-op"]}]))))

(defn- handle [^Socket s respond received]
  (try
    (let [in (BufferedInputStream. (.getInputStream s))
          ^OutputStream out (.getOutputStream s)]
      (loop []
        (let [msg (n/read-message in)]
          (swap! received conj msg)
          (let [r (respond msg)]
            (cond
              (= :close r) (.close s)
              (= :silent r) (recur)
              :else (do (doseq [m r]
                          (if (bytes? m)
                            (.write out ^bytes m)
                            (.write out (n/encode (merge {"id" (get msg "id")} (when-let [sid (get msg "session")] {"session" sid}) m)))))
                        (.flush out)
                        (recur)))))))
    (catch Exception _ nil)
    (finally (try (.close s) (catch Exception _ nil)))))

(defn start!
  "Starts a fake server answering with `respond` (message -> replies). Returns {:port :received
   (atom of every message) :connections (atom count) :stop fn}."
  [respond]
  (let [ss (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))
        received (atom [])
        connections (atom 0)
        t (Thread. (fn []
                     (try
                       (loop []
                         (let [s (.accept ss)]
                           (swap! connections inc)
                           (doto (Thread. (fn [] (handle s respond received))) (.setDaemon true) (.start)))
                         (recur))
                       (catch Exception _ nil))))]
    (.setDaemon t true)
    (.start t)
    {:port (.getLocalPort ss) :received received :connections connections
     :stop #(try (.close ss) (catch Exception _ nil))}))

(defn ops-received [srv] (mapv #(get % "op") @(:received srv)))
