# golden-split

What the adapter wrote for the vectors v1 to v5 before it had `--global-mode`, recorded as it was: each case's partition files
byte for byte, its rejects, and `split_manifest.json` and `report.json` with the values that differ per run (`runId`,
`generatedAt`, `output`, `input.uri`, `input.versionId`) removed: for a local file the version id is a fingerprint of its size and
modification time, which differs on every checkout, and `input.md5` already pins the content.
`AdapterSplitGoldenTest` runs `--global-mode=split` over the same inputs and compares.
