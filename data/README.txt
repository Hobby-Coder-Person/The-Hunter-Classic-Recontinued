Your captured profile lives here as json_connect_results.json.

EASIEST WAY (while the official servers are still up - before 11 Nov 2026):

  1. Start the game normally (Steam > Play) and reach the main menu, so it
     downloads a fresh copy of your account state. Quit.
  2. Open the tool (java\run.cmd) and press "Capture snapshot from game".

That is it. The tool finds the game's cached copy, checks it really is an
account snapshot, and keeps your previous capture as a timestamped .bak.

BY HAND, if you prefer:

  1. Delete the caches in your game folder:  game\json_*.json  and  game\jwt.json
  2. Start the game normally and reach the main menu
  3. Copy game\json_connect_results.json into this folder


WHAT THE FILES ARE

  json_connect_results.json        what the emulator serves: your offline
                                   character, with whatever unlocks you chose
  json_connect_results.json.orig   the pristine capture. Every edit is rebuilt
                                   from this, so "Restore captured original"
                                   always gets you back exactly what the
                                   servers sent.
  json_connect_results.json.*.bak  previous captures, kept automatically
  json_expedition.json             the hunt the game starts in (reserve,
                                   position, time of day)
  json_config.json                 which domains the client should use

That snapshot IS your offline character - inventory, licences, money,
progress. Back this folder up somewhere safe. After the shutdown it cannot
be recreated.

It also contains personal data (handle, e-mail, Steam id, user id). It is
gitignored. Do not publish it.

If you have no snapshot and the servers are gone: the emulator will serve
nothing and the game will sit at "connecting" forever. Any other player's
snapshot will work - you simply become that hunter.
