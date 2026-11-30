# v7: the global layout

The inputs of v6 (ids written once, the identity report), run with `--identity-studies` given. `global/` holds the expected output: the
study partitions have their own 4 data rows only, and the partition `global` has each of the 18 accepted global rows once (patient 3's
`SUBJ-3` once, though it is in two study partitions). `global/expected-partitions.csv` lists every output row as
`partition,patient,path,nval,tval,ts` and `global/expected-report.json` the counts the run must show. All data is synthetic.
