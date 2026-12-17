Curated or captured server responses.

The emulator checks this folder before its own route table, so a file here
overrides whatever the built-in code would have answered:

    data/responses/<hostname>/<url path>[.json]

Examples:

    data/responses/apiv2.thehunter.com/api/hunter/v2/StartGame.json
    data/responses/api.thehunter.com/v1/Inventory/move_multiple2.json

This is how the toolkit gets extended without anyone rebuilding it. If you
find a call the emulator answers badly, and you can still see what the real
server said (or you work out a body the client accepts), drop it in here and
it is served from the next request onward.

The companion folder data/capture/ is written by the emulator: every request
it could only answer generically is saved there with its body, so the gaps
are at least visible. Those files can contain your own account state - do not
publish them without looking.
