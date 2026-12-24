# Protocol test vectors

`protocol-vectors.json` is a language-neutral set of input/expected-output pairs for the
protocol layer: status decoding (including `BedJetState` power and fan staleness), command
encoding and refusals, the snap functions, and the checksum.

**Python is the authority.** Every expected value is produced by calling the real functions in
`src/bedjet_local/`; nothing is hand-typed. Other ports (the Kotlin code under `android/core`)
consume this file in their own tests, so they are checked against the same ground truth.

Regenerate after any protocol change:

    uv run python tests/vectors/generate.py          # rewrite the JSON
    uv run python tests/vectors/generate.py --check  # exit 1 if the committed file is stale

`tests/unit/test_vectors.py` fails if the committed file drifts from a fresh generation.

Decode vectors carry a `source`:

- `fixture`: bytes captured from the real device (see `tests/fixtures/PROVENANCE.md`).
- `synthetic`: bytes derived from a fixture or built by hand. These only prove the two
  implementations agree with each other; they say nothing about the hardware.

Encode and snap entries with `"error": true` are inputs the Python code refuses
(`CommandError`); a port must refuse them too. Nothing here touches Bluetooth.
