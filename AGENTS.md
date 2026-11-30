# agy-pocket: rules for agents

## agy

Only the user runs the `agy` CLI. Agents never start it in any way: not
from a shell, not through `agy-pocket run`, and not through the capture
tool in `mac/tools/capture`.

To work with agy's behaviour, use what is already recorded:

- the recordings in `mac/fixtures/agy-1.5.20/` and the tests that replay
  them;
- a stand-in passed to `agy-pocket run --agy <script>`, such as
  `mac/agy-pocket/tests/fixtures/fake_agy.py` or a script that replays a
  recording's `output.bin`.

When a task needs agy's live behaviour (a new recording, a newer agy
version), stop and ask the user to run agy, and give them the exact command.
