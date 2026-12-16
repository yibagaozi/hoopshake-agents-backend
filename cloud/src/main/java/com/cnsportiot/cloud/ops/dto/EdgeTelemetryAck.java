package com.cnsportiot.cloud.ops.dto;

import java.util.List;

/**
 * 遥测上报回执。
 *
 * @param rejectedItems  缺少必填字段或数值非法而未入库的条数。其余条目照常入库,整批不会因此失败
 * @param rejectReasons  前几条被拒原因,便于在场边排查
 */
public record EdgeTelemetryAck(
        String edgeId,
        int acceptedLogs,
        int duplicatedLogs,
        int acceptedMetrics,
        int duplicatedMetrics,
        int acceptedRuns,
        int updatedRuns,
        int rejectedItems,
        List<String> rejectReasons) {

    public EdgeTelemetryAck(String edgeId, int acceptedLogs, int duplicatedLogs,
                            int acceptedMetrics, int duplicatedMetrics, int acceptedRuns, int updatedRuns) {
        this(edgeId, acceptedLogs, duplicatedLogs, acceptedMetrics, duplicatedMetrics,
                acceptedRuns, updatedRuns, 0, List.of());
    }
}
