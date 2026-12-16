package com.cnsportiot.contracts.id;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 课次 id 推导与带类型前缀的 id。参考向量与 Python uuid.uuid5、PostgreSQL uuid_generate_v5 的结果一致 */
class OccurrenceIdsTest {

    private static final UUID L1 = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID L2 = UUID.fromString("0b5e7a2c-9f1d-4c3e-8a6b-2d4f6e8a0c1e");

    @Test
    void referenceVectors() {
        assertThat(OccurrenceIds.of(L1, LocalDate.of(2026, 10, 14)))
                .hasToString("f22c1a5d-e1c5-5cc0-ae7c-715bc796fa89");
        assertThat(OccurrenceIds.of(L2, LocalDate.of(2027, 3, 2)))
                .hasToString("a3908a4e-3af3-5e15-b376-f94edd1fce53");
    }

    @Test
    void version5_andRfcVariant() {
        UUID id = OccurrenceIds.of(L2, LocalDate.of(2027, 3, 2));
        assertThat(id.version()).isEqualTo(5);
        assertThat(id.variant()).isEqualTo(2);
    }

    @Test
    void name_usesLowercaseLessonId() {
        UUID upper = UUID.fromString("0B5E7A2C-9F1D-4C3E-8A6B-2D4F6E8A0C1E");
        assertThat(OccurrenceIds.name(upper, LocalDate.of(2027, 3, 2)))
                .isEqualTo("occurrence:0b5e7a2c-9f1d-4c3e-8a6b-2d4f6e8a0c1e:2027-03-02");
    }

    @Test
    void matches_rejectsForeignIds() {
        LocalDate day = LocalDate.of(2026, 10, 14);
        UUID occ = OccurrenceIds.of(L1, day);
        assertThat(OccurrenceIds.matches(occ, L1, day)).isTrue();
        assertThat(OccurrenceIds.matches(L1, L1, day)).as("课程 id 冒充课次 id").isFalse();
        assertThat(OccurrenceIds.matches(occ, L1, day.plusDays(1))).isFalse();
        assertThat(OccurrenceIds.matches(UUID.randomUUID(), L1, day)).as("录制 id 冒充课次 id").isFalse();
        assertThat(OccurrenceIds.matches(null, L1, day)).isFalse();
    }

    @Test
    void typedKeys_roundTrip() {
        String key = TypedKeys.occurrence(L1);
        assertThat(key).isEqualTo("occ_" + L1);
        assertThat(TypedKeys.kindOf(key)).contains(TypedKeys.Kind.OCCURRENCE);
        assertThat(TypedKeys.decode(TypedKeys.Kind.OCCURRENCE, key)).contains(L1);
        assertThat(TypedKeys.decode(TypedKeys.Kind.LESSON, key)).isEmpty();
        assertThat(TypedKeys.decode(TypedKeys.Kind.OCCURRENCE, "occ_not-a-uuid")).isEmpty();
        assertThat(TypedKeys.kindOf(L1.toString())).isEmpty();
    }

    @Test
    void require_explainsWhatWasReceived() {
        assertThatThrownBy(() -> TypedKeys.require(TypedKeys.Kind.OCCURRENCE, TypedKeys.recording(L1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("期望课次 id(occ_…)")
                .hasMessageContaining("录制 id");
        assertThatThrownBy(() -> TypedKeys.require(TypedKeys.Kind.LESSON, L1.toString()))
                .hasMessageContaining("无类型前缀的值");
        assertThat(TypedKeys.require(TypedKeys.Kind.LESSON, TypedKeys.lesson(L1))).isEqualTo(L1);
    }
}
