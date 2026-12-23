# Worker deadlines

Can one worker finish every report on time? Run a local calculation in ECA before choosing a queue or a hosted service.

## Install

Use ECA 0.172.0 or newer for modules. Run `/plugin-install worker-deadlines@eca` and restart ECA. If your pinned marketplace predates this plugin, review the changes before running `/plugin-update eca`. That updates the shared pin for all plugins from this source.

## Check a batch

```text
/worker-deadlines 2x90@150 4x90@600
```

Each group is `count x seconds-per-job @ seconds-until-due`, without spaces. Enter 1–64 groups of positive whole numbers up to 999999. All jobs must be ready now, independent and able to run in any order.

Six 90-second reports fit in ten minutes overall. But two are due after 150 seconds, and one worker needs 180 seconds for those two. The command reports a 30-second miss and a lower bound of two workers. Try `/worker-deadlines 2x90@180 4x90@600` to see the exact boundary.

The calculation adds all work due by each deadline, earliest first. A single job longer than its deadline needs a different approach. Extra workers alone cannot fix it. Measure queue delay, startup, retries and delivery separately.

## Optional retry estimate

The command returns text locally without invoking a model or a service. It does not send your numbers anywhere. Like other chat content, the result may become context for later prompts.

The plugin also registers `primitive-worker-docs`, **disabled by default**. If your editor supports starting a disabled MCP server for one session, choose that action (in ECA for Emacs, **Start once**). Its read-only `estimate_job` tool accepts the following synthetic inputs.

```json
{"runs": 1, "timeoutSeconds": 600, "maxAttempts": 2, "attemptSeconds": [600, 20]}
```

Compare the estimated charge with the credit hold for a retry. Use measured job times for the deadline check. Requests go to `https://primitivesystems.dev/mcp` with `DNT: 1`. No Primitive account or key is needed. The server cannot start jobs. Keep private data and credentials out of tool arguments. [Data policy](https://github.com/primitivesystemsdev/examples/blob/main/docs/documentation-privacy.md)
