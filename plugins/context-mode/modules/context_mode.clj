(ns eca-plugins.context-mode
  "context-mode, as an ECA module (ECA 0.172.0 and later).

   It runs the plugin's six hooks as ECA events, and drops those hooks from
   the config while it is active, so exactly one of them runs. ECA versions
   without modules ignore this folder and keep running the hooks.

   The ECA <-> context-mode translation stays in `hooks/ctx-eca-adapter.mjs`:
   context-mode only speaks the Claude Code hook protocol, so this module
   builds the payload ECA sends a hook, runs the adapter with node, and maps
   its reply back onto ECA's event changes. Nothing is reimplemented here."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as string]
   [eca.api :as eca]))

(def ^:private plugin-hook-prefix "context-mode::")

(def ^:private pre-tool-tools
  "The tools the plugin's `preToolCall` hook matched."
  #{"eca__shell_command" "eca__read_file" "eca__grep"})

(def ^:private post-tool-tools
  "The tools the plugin's `postToolCall` hook matched."
  #{"eca__shell_command" "eca__read_file" "eca__write_file"
    "eca__edit_file" "eca__move_file" "eca__grep"
    "eca__directory_tree" "eca__git" "eca__ask_user"})

(def ^:private adapter
  "The translation layer, in the plugin's hooks folder. `*file*` is this
   module's own path, which the loader sets."
  (some-> *file*
          fs/parent
          fs/parent
          (fs/path "hooks" "ctx-eca-adapter.mjs")
          str))

(def ^:private warned* (atom false))

(defn- warn-once! [ctx & args]
  (when (compare-and-set! warned* false true)
    (apply eca/log ctx :warn args)))

;; -- settings -------------------------------------------------------

(def ^:private read-policies #{"noreplace" "trim" "off"})

(defn- adapter-env
  "The adapter reads its settings from the environment, so the module's
   config keys become its variables. An unset key leaves the variable
   alone, which keeps the adapter's own defaults and settings files."
  [ctx]
  (let [{:keys [readPolicy sessionId root debug]} (:contextMode (eca/config ctx))
        ;; ECA versions with modules all forward the chat id as
        ;; _meta.sessionId (0.171.0+), so "on" is the right default, and the
        ;; module sends no eca_version for the adapter to decide from.
        sessionId (or sessionId "on")
        root (some-> root str string/trim)]
    (cond-> {}
      (contains? read-policies readPolicy)
      (assoc "CONTEXT_MODE_ECA_READ_POLICY" readPolicy)

      (contains? #{"on" "off"} sessionId)
      (assoc "CONTEXT_MODE_ECA_SESSION_ID" sessionId)

      (not (string/blank? root))
      (assoc "CONTEXT_MODE_ROOT" root)

      (true? debug)
      (assoc "CONTEXT_MODE_ECA_DEBUG" "1"))))

;; -- running the adapter --------------------------------------------

(defn- base-payload
  "What every hook gets from ECA: the chat id, and the project folders the
   adapter resolves the context-mode worktree from."
  [ctx]
  (let [workspaces (eca/workspaces ctx)]
    {:chat_id (:id (eca/chat ctx))
     :workspaces workspaces
     :cwd (first workspaces)}))

(defn- run-adapter
  "Runs the adapter for `event` with `payload`, and returns its reply, with
   keyword keys, or nil when it has nothing to say. Never throws: a broken
   adapter costs routing guidance, never a failed tool call."
  [ctx event payload]
  (if (nil? adapter)
    (do
      (warn-once! ctx (str "context-mode: no adapter next to the module at "
                           (pr-str *file*)))
      nil)
    (try
      (let [{:keys [exit out]} (eca/shell! ctx
                                           (str "node \"" adapter "\" " event)
                                           {:input (json/generate-string payload)
                                            :env (adapter-env ctx)
                                            :timeout-ms 30000})
            text (some-> out str string/trim)]
        (when (and (= 0 exit) (not (string/blank? text)))
          (json/parse-string text true)))
      (catch Exception e
        (eca/log ctx :debug "context-mode: the adapter failed:"
                 (ex-message e))
        nil))))

(defn- text-of [value]
  (let [text (some-> value str string/trim)]
    (when-not (string/blank? text) text)))

(defn- changes
  "The event changes the adapter's reply asks for. ECA keeps the ones the
   event accepts, so one mapping serves every event: `:approval` and
   `:additional-context` for a tool call, `:result` for a replaced tool
   result, `:prompt` for a rewritten request."
  [reply]
  (when (map? reply)
    (let [approval (some-> (:approval reply) keyword)
          replaced-output (:replacedOutput reply)
          replaced-prompt (:replacedPrompt reply)]
      (cond-> nil
        (contains? #{:allow :ask :deny} approval)
        (assoc :approval approval)

        (text-of (:additionalContext reply))
        (assoc :additional-context (text-of (:additionalContext reply)))

        (string? replaced-output)
        (assoc :result replaced-output)

        (string? replaced-prompt)
        (assoc :prompt replaced-prompt)))))

;; -- events ---------------------------------------------------------

(defn- chat-started
  "`chatStart`: the resume guidance, and the warning when the installed
   context-mode has not been validated."
  [ctx _event]
  (changes (run-adapter ctx "chatstart"
                        (assoc (base-payload ctx) :hook_type "chatStart"))))

(defn- before-request
  "`preRequest`: the prompt context-mode journals and recalls."
  [ctx event]
  (changes (run-adapter ctx "prerequest"
                        (merge (base-payload ctx)
                               {:hook_type "preRequest"
                                :prompt (:prompt event)}))))

(defn- tool-and-server
  "The tool name and server as ECA's hook payload carries them: the bare
   name (`shell_command`, not `eca__shell_command`) and its server. The
   adapter maps that name to the Claude tool, and its read guard keys on
   `read_file`, so the full name would slip past both."
  [event]
  (let [full (str (:tool event))
        server (:server event)
        prefix (when (string? server) (str server "__"))]
    {:tool_name (if (and prefix (string/starts-with? full prefix))
                  (subs full (count prefix))
                  full)
     :server server}))

(defn- before-call
  "`preToolCall`: the routing guard, and context-mode's own decisions."
  [ctx event]
  (changes (run-adapter ctx "pretoolcall"
                        (merge (base-payload ctx)
                               (tool-and-server event)
                               {:hook_type "preToolCall"
                                :tool_input (:arguments event)
                                :tool_call_id (:tool-call-id event)
                                :approval (some-> (:approval event) name)}))))

(defn- result-text
  "A tool result as text, as the hook payload ECA builds for a postToolCall
   hook: the text of its contents, an image becoming a placeholder."
  [result]
  (if (string? result)
    result
    (->> (:contents result)
         (reduce (fn [acc {:keys [type text media-type]}]
                   (case type
                     :text (str acc text "\n")
                     :image (str acc "[Image: " media-type "]\n")
                     acc))
                 ""))))

(defn- tool-called
  "`postToolCall`: the trimmed result and the journaled tool call."
  [ctx event]
  (changes (run-adapter ctx "posttoolcall"
                        (merge (base-payload ctx)
                               (tool-and-server event)
                               {:hook_type "postToolCall"
                                :tool_input (:arguments event)
                                :tool_response (result-text (:result event))
                                :error (:error? event)
                                :tool_call_id (:tool-call-id event)}))))

(defn- before-compact
  "`preCompact`: context-mode v2 has no such event, and v1 only journals it,
   so the adapter's reply changes nothing ECA can use here."
  [ctx event]
  (run-adapter ctx "precompact"
               (merge (base-payload ctx)
                      {:hook_type "preCompact"
                       :triggered (some-> (:trigger event) name)}))
  nil)

(defn- after-compact
  "`postCompact`: the resume snapshot, so the model need not ask for it."
  [ctx event]
  (changes (run-adapter ctx "postcompact"
                        (merge (base-payload ctx)
                               {:hook_type "postCompact"
                                :triggered (some-> (:trigger event) name)}))))

;; -- replacing the hooks --------------------------------------------

(defn- plugin-hook? [hook-name]
  (and (or (string? hook-name) (keyword? hook-name))
       (string/starts-with? (name hook-name) plugin-hook-prefix)))

(defn- drop-plugin-hooks
  "`:config/resolve`: drops the plugin's hooks, which this module replaces,
   so a tool call isn't routed twice. When the module is disabled or fails,
   this doesn't run and the hooks stay; and while the adapter can't be
   found, it leaves them too, rather than leave the plugin with neither."
  [_ctx {:keys [config]}]
  (let [hooks (:hooks config)]
    (when (and adapter
               (map? hooks)
               (some plugin-hook? (keys hooks)))
      {:config (assoc config :hooks
                      (into {} (remove (comp plugin-hook? key)) hooks))})))

(def module
  {:id :eca-plugins/context-mode
   :description (str "Routes large tool output through context-mode: "
                     "sandboxed execution, FTS5 search and session "
                     "continuity across compactions.")
   :version "1.0.0"
   :config-spec
   {:contextMode
    {:readPolicy
     {:type :enum
      :values ["noreplace" "trim" "off"]
      :doc (str "What an unbounded read of a large file does: \"noreplace\" "
                "denies it (the default), \"trim\" also trims read results "
                "over 4 KB to a ctx_search handle, \"off\" leaves read_file "
                "alone. Unset keeps the plugin's settings files in charge.")}
     :sessionId
     {:type :enum
      :values ["on" "off" "auto"]
      :default "on"
      :doc (str "Whether ECA forwards the chat id as _meta.sessionId: \"on\" "
                "(the default), which every ECA with modules does. \"auto\" "
                "lets the adapter decide, \"off\" rewrites context-mode's "
                "ctx_resume hint to a worktree search.")}
     :root
     {:type :string
      :doc (str "The context-mode package root, when it is not on PATH, "
                "e.g. a development build.")}
     :debug
     {:type :boolean
      :default false
      :doc "Log the adapter's diagnostics to ECA's log."}}}
   :event-handlers
   {:chat/started chat-started
    :chat/before-request before-request
    :tool/before-call {:match {:tool pre-tool-tools}
                       :handler before-call}
    :tool/called {:match {:tool post-tool-tools}
                  :handler tool-called}
    :chat/before-compact before-compact
    :chat/after-compact after-compact
    :config/resolve drop-plugin-hooks}})
