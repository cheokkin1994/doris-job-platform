package com.dorisjobs;

import com.dorisjobs.sql.SqlPolicy;

import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;

class SqlPolicyTest {
    private final SqlPolicy sql=new SqlPolicy();
    @Test void rejectsWritesAndStackedStatements(){
        for(String text:new String[]{"DELETE FROM x","SELECT 1; DROP TABLE x","SELECT 1 INTO OUTFILE '/tmp/file'","SELECT SLEEP(30)","/*! SELECT 1 */"})
            assertThatThrownBy(()->sql.select(text)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void acceptsCteAndLiteralSemicolons(){assertThat(sql.select("WITH q AS (SELECT ';' AS value) SELECT * FROM q;")).contains("WITH q");}
    @Test void rejectsMalformedIdentifiersAndParameters(){assertThatThrownBy(()->sql.table("db.table;DROP"));assertThatThrownBy(()->sql.renderDate("SELECT ${dt}, ${evil}",java.time.LocalDate.now(),"SINGLE_DAY"));}
    @Test void dateRangeUsesExclusiveFollowingDay(){assertThat(sql.renderDate("SELECT ${start_dt} AS a, ${end_dt} AS b",java.time.LocalDate.of(2026,3,31),"DATE_RANGE")).contains("2026-03-31","2026-04-01");}
}
