package edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized;

import edu.harvard.hms.dbmi.avillach.hpds.etl.jobs.harmonized.HarmonizedParityCheckJob.Verdict;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository.ConceptAggregate;
import edu.harvard.hms.dbmi.avillach.hpds.etl.repository.HarmonizedDataRepository.ConceptParity;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/** How one concept path's two sides are judged; the job itself runs in {@link HarmonizedParityCheckJobIT}. */
class HarmonizedParityCheckJobTest {

    private static ConceptAggregate agg(long rows, long participants, String sum, String digest) {
        return new ConceptAggregate(rows, participants, sum == null ? 0 : rows, sum == null ? null : new BigDecimal(sum),
                digest == null ? 0 : rows, digest);
    }

    @Test
    void equal_measures_match_even_when_the_sums_differ_only_in_scale() {
        var r = HarmonizedParityCheckJob.classify(new ConceptParity("µaµ", agg(3, 3, "365", null), agg(3, 3, "365.00", null)));

        assertThat(r.verdict()).isEqualTo(Verdict.MATCH);
        assertThat(r.differences()).isEmpty();
    }

    @Test
    void names_every_measure_that_differs() {
        var r = HarmonizedParityCheckJob.classify(new ConceptParity("µaµ", agg(4, 4, null, "d1"), agg(4, 3, null, "d2")));

        assertThat(r.verdict()).isEqualTo(Verdict.DIFFERENT);
        assertThat(r.differences()).containsExactly("participants", "textDistribution");
    }

    @Test
    void a_path_on_one_side_only_says_which() {
        assertThat(HarmonizedParityCheckJob.classify(new ConceptParity("µaµ", agg(1, 1, null, "d"), null)).verdict())
                .isEqualTo(Verdict.ONLY_LEGACY);
        assertThat(HarmonizedParityCheckJob.classify(new ConceptParity("µaµ", null, agg(1, 1, null, "d"))).verdict())
                .isEqualTo(Verdict.ONLY_CURRENT);
    }
}
