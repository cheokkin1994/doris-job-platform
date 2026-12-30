package com.dorisjobs.scheduler;

import com.dorisjobs.sql.SqlPolicy;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = "spring.main.keep-alive=false")
class SchedulerApplicationTest {
    @Test
    void bootsWithoutWebOrDatabase(@Autowired ApplicationContext context) {
        assertThat(context.getBeansOfType(SqlPolicy.class)).hasSize(1);
        assertThat(context.getBeansOfType(DataSource.class)).isEmpty();
        assertThat(context.containsBean("platformController")).isFalse();
    }
}
