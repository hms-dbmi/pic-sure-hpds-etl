# v6: ids written once, with the identity report

Two studies, `phs000000.c1` and `phs999999.c1`; patient 3 holds both, patients 1 and 4 one each. The global file is in the shape
of the generator that writes each source-id row once for all studies (rows in no particular order): `SUBJ-3` occurs once, though
patient 3 is in two studies, and its two sample ids, `SAMP-3-A` and `SAMP-3-B`, each occur once and belong to one study each.
`inputs/global_allconcepts_identity_studies.csv` lists the studies of every id row, so run with `--identity-studies` set to it every
row goes to the partitions of its own studies (`SUBJ-3` to both, `SAMP-3-A` to `phs000000.c1` only, `SAMP-3-B` to `phs999999.c1`
only); without it the run stops with `ID_ROWS_NOT_PATIENT_LEVEL` (the `cases` key). All data is synthetic.
