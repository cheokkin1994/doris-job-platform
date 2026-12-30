package com.dorisjobs;

import com.dorisjobs.sql.BackfillTemplates;
import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;
class BackfillTemplatesTest {
    @Test void changesOnlyDateEqualityNotStringsOrOtherTimeFunctions(){
        String sql="SELECT 'dt = CURRENT_DATE()' AS note, NOW() AS at FROM ods.orders o WHERE o.dt=CURRENT_DATE() AND o.created_at<NOW()";
        assertThat(BackfillTemplates.suggest(sql,"dt")).contains("'dt = CURRENT_DATE()'","NOW()", "o.dt = ${dt}");
    }
    @Test void supportsUnionAndYesterdayButLeavesUnrecognizedPredicatesForReview(){
        String sql="SELECT dt,a FROM t WHERE dt=DATE_SUB(CURRENT_DATE(), INTERVAL 1 DAY) UNION ALL SELECT dt,a FROM u WHERE dt=CURRENT_DATE()";
        assertThat(BackfillTemplates.suggest(sql,"dt")).contains("UNION ALL").doesNotContain("DATE_SUB","CURRENT_DATE");
        assertThat(BackfillTemplates.suggest("SELECT dt FROM t WHERE dt BETWEEN '2026-01-01' AND '2026-02-01'","dt")).doesNotContain("${dt}");
    }
}
