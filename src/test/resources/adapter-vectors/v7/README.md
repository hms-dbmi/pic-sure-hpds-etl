# v7: the three global modes

The inputs of v6 (ids written once, the identity report) run three ways, with `--identity-studies` given. `split/` is the layout of
v6: every global row in the study partitions of the patients it belongs to. `both/` adds the partition `global`, holding each of the
18 global rows once (patient 3's `SUBJ-3` once, though it is in two study partitions). `global/` leaves the study partitions with
their own 4 data rows and puts the 18 global rows in `global` only. Each directory has the `expected-partitions.csv` (every output row
as `partition,patient,path,nval,tval,ts`, with the partition `global` for `global-allConcepts.csv`) and the `expected-report.json` that
the run must show. All data is synthetic.
