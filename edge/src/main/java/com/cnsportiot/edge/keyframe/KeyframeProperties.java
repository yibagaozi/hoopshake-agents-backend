package com.cnsportiot.edge.keyframe;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 出手关键帧:算法在动作 finalize 时写出"蓄力"和"出手"两张图,edge 转存后推给大屏。
 *
 * <pre>
 * hoopshake:
 *   edge:
 *     keyframes:
 *       enabled: true
 *       source-root:            # 留空 = hoopshake.edge.live.algo-outputs-dir(算法 data/outputs/live)
 *       retention-days: 7       # 未在录制时的关键帧(live 桶)保留天数;录制中的随录制目录保存
 *       max-image-bytes: 2097152
 *       allow-inline: true      # 允许算法直接在事件里给 base64 图片(算法与 edge 不同机时用)
 * </pre>
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "hoopshake.edge.keyframes")
public class KeyframeProperties {

    /** 总开关。关闭后不转存、不推 actionKeyframes,大屏退回示意图 */
    private boolean enabled = true;

    /** 算法关键帧路径的根目录;留空时取 hoopshake.edge.live.algo-outputs-dir */
    private String sourceRoot;

    /** live 桶(未在录制时产生的关键帧)的保留天数,0 表示不清理 */
    private int retentionDays = 7;

    /** 单张图片大小上限,超过的不转存 */
    private long maxImageBytes = 2L * 1024 * 1024;

    /** 是否接受事件里内联的 base64 图片 */
    private boolean allowInline = true;
}
