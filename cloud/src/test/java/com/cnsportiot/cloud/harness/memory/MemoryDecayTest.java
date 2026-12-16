package com.cnsportiot.cloud.harness.memory;

import com.cnsportiot.cloud.domain.enums.MemoryKind;
import com.cnsportiot.cloud.domain.enums.MemorySource;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class MemoryDecayTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-04T08:00:00Z");
    private static final BigDecimal ONE = BigDecimal.ONE;

    @Test
    void freshTeacherMemory_scoresItsImportance() {
        assertThat(MemoryDecay.score(MemoryKind.GOAL, MemorySource.TEACHER, new BigDecimal("0.800"), NOW, NOW))
                .isCloseTo(0.8, within(1e-9));
    }

    @Test
    void halvesAfterOneHalfLife() {
        int h = MemoryKind.WEAKNESS.halfLifeDays();
        double s = MemoryDecay.score(MemoryKind.WEAKNESS, MemorySource.TEACHER, ONE, NOW.minusDays(h), NOW);
        assertThat(s).isCloseTo(0.5, within(1e-6));
    }

    @Test
    void injuryOutlivesNote() {
        OffsetDateTime confirmed = NOW.minusDays(30);
        double injury = MemoryDecay.score(MemoryKind.INJURY, MemorySource.TEACHER, ONE, confirmed, NOW);
        double note = MemoryDecay.score(MemoryKind.NOTE, MemorySource.TEACHER, ONE, confirmed, NOW);
        assertThat(injury).isGreaterThan(0.6);
        assertThat(note).isLessThan(0.3);
    }

    @Test
    void sourceWeight_teacherAboveSystemAboveStudent() {
        double t = MemoryDecay.score(MemoryKind.NOTE, MemorySource.TEACHER, ONE, NOW, NOW);
        double sys = MemoryDecay.score(MemoryKind.NOTE, MemorySource.SYSTEM, ONE, NOW, NOW);
        double stu = MemoryDecay.score(MemoryKind.NOTE, MemorySource.STUDENT, ONE, NOW, NOW);
        assertThat(t).isGreaterThan(sys);
        assertThat(sys).isGreaterThan(stu);
    }

    @Test
    void reconfirmation_resetsDecay() {
        double old = MemoryDecay.score(MemoryKind.WEAKNESS, MemorySource.SYSTEM, ONE, NOW.minusDays(60), NOW);
        double reconfirmed = MemoryDecay.score(MemoryKind.WEAKNESS, MemorySource.SYSTEM, ONE, NOW.minusDays(1), NOW);
        assertThat(reconfirmed).isGreaterThan(old * 3);
    }

    @Test
    void futureConfirmation_treatedAsNow() {
        assertThat(MemoryDecay.score(MemoryKind.NOTE, MemorySource.TEACHER, ONE, NOW.plusDays(3), NOW))
                .isCloseTo(1.0, within(1e-9));
    }

    @Test
    void missingFields_useDefaults_andImportanceIsClamped() {
        assertThat(MemoryDecay.score(null, null, null, null, NOW))
                .isCloseTo(MemoryDecay.DEFAULT_IMPORTANCE * MemorySource.STUDENT.weight(), within(1e-9));
        assertThat(MemoryDecay.score(MemoryKind.NOTE, MemorySource.TEACHER, new BigDecimal("3"), NOW, NOW))
                .isCloseTo(1.0, within(1e-9));
    }
}
