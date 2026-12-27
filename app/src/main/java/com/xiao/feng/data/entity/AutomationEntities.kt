package com.xiao.feng.data.entity

import androidx.room.Entity
import androidx.room.ForeignKey

/** Nullable enabled columns represent inheritance of an entire rule group. */
@Entity(
    tableName = "red_packet_rules",
    primaryKeys = ["scopeType", "talkerId", "memberId"],
)
data class RedPacketRuleEntity(
    val scopeType: String,
    val talkerId: String,
    val memberId: String,
    val grabEnabled: Boolean? = null,
    val grabSelfEnabled: Boolean? = null,
    /** 红包个数过滤: 只抢不少于 minSharesValue 人的红包。 */
    val minSharesEnabled: Boolean? = null,
    val minSharesValue: String? = null,
    val receiveMode: String? = null,
    val timeEnabled: Boolean? = null,
    val timeStartMinute: Int? = null,
    val timeEndMinute: Int? = null,
    val keywordEnabled: Boolean? = null,
    val keywordMode: String? = null,
    val keywordRegex: String? = null,
    val keywordIgnoreCase: Boolean? = null,
    val skipKeywordEnabled: Boolean? = null,
    val skipKeywordMode: String? = null,
    val skipKeywordRegex: String? = null,
    val skipKeywordIgnoreCase: Boolean? = null,
    val pauseEnabled: Boolean? = null,
    val pauseKeywordMode: String? = null,
    val pauseKeywordRegex: String? = null,
    val pauseKeywordIgnoreCase: Boolean? = null,
    val pauseSeconds: String? = null,
    val delayEnabled: Boolean? = null,
    val delayBaseMs: String? = null,
    val delayRandomRangeMs: String? = null,
    /** 额外随机延迟的最小值; 旧行没有该列, 读取时按 0 处理。 */
    val delayRandomMinMs: String? = null,
    /** 红包个数达到该值时改用大包延迟; 空表示不区分大小包。 */
    val bigSharesThreshold: String? = null,
    val bigDelayBaseMs: String? = null,
    val bigDelayRandomMinMs: String? = null,
    val bigDelayRandomRangeMs: String? = null,
    val notificationEnabled: Boolean? = null,
    val replyEnabled: Boolean? = null,
    val replyText: String? = null,
    /** 红包回复随机延时范围 (秒), 随回复规则一起保存。 */
    val replyMinDelaySeconds: String? = null,
    val replyMaxDelaySeconds: String? = null,
    /** 抢到后回复的概率 (0-100), 100 表示每次都回。 */
    val replyProbability: String? = null,
    /** 回复时一并发送的本地表情包绝对路径; 为空表示只发文字。 */
    val replyStickerPath: String? = null,
)

@Entity(
    tableName = "transfer_rules",
    primaryKeys = ["scopeType", "talkerId", "memberId"],
)
data class TransferRuleEntity(
    val scopeType: String,
    val talkerId: String,
    val memberId: String,
    val acceptEnabled: Boolean? = null,
    val timeEnabled: Boolean? = null,
    val timeStartMinute: Int? = null,
    val timeEndMinute: Int? = null,
    val amountEnabled: Boolean? = null,
    val amountMinimumYuan: String? = null,
    val amountMaximumYuan: String? = null,
    val memoKeywordEnabled: Boolean? = null,
    val memoKeywordMode: String? = null,
    val memoKeywordRegex: String? = null,
    val memoKeywordIgnoreCase: Boolean? = null,
    val delayEnabled: Boolean? = null,
    val delayBaseMs: String? = null,
    val delayRandomRangeMs: String? = null,
    val notificationEnabled: Boolean? = null,
    val replyEnabled: Boolean? = null,
    val replyText: String? = null,
)

@Entity(
    tableName = "moment_automation_rules",
    primaryKeys = ["featureKind", "scopeType", "ownerId"],
)
data class MomentAutomationRuleEntity(
    val featureKind: String,
    val scopeType: String,
    val ownerId: String,
    val processEnabled: Boolean? = null,
    val actionEnabled: Boolean? = null,
    val actionValue: String? = null,
    val modeEnabled: Boolean? = null,
    val modeValue: String? = null,
    val intervalEnabled: Boolean? = null,
    val intervalMilliseconds: String? = null,
    val timeEnabled: Boolean? = null,
    val timeStartMinute: Int? = null,
    val timeEndMinute: Int? = null,
    val keywordEnabled: Boolean? = null,
    val keywordMode: String? = null,
    val keywordRegex: String? = null,
    val keywordIgnoreCase: Boolean? = null,
    val contentTypeEnabled: Boolean? = null,
    val maximumAgeEnabled: Boolean? = null,
    val maximumAgeHours: String? = null,
)

@Entity(
    tableName = "red_packet_keywords",
    primaryKeys = ["scopeType", "talkerId", "memberId", "ruleKind", "position"],
    foreignKeys = [ForeignKey(
        entity = RedPacketRuleEntity::class,
        parentColumns = ["scopeType", "talkerId", "memberId"],
        childColumns = ["scopeType", "talkerId", "memberId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class RedPacketKeywordEntity(
    val scopeType: String,
    val talkerId: String,
    val memberId: String,
    val ruleKind: String,
    val position: Int,
    val text: String,
    /** REPLY 专用: 这条回复附带的本地表情包; 为空表示只发文字。 */
    val stickerPath: String? = null,
    /** REPLY 专用: 附带表情包的概率 (0-100)。 */
    val stickerProbability: String? = null,
)

@Entity(
    tableName = "transfer_keywords",
    primaryKeys = ["scopeType", "talkerId", "memberId", "position"],
    foreignKeys = [ForeignKey(
        entity = TransferRuleEntity::class,
        parentColumns = ["scopeType", "talkerId", "memberId"],
        childColumns = ["scopeType", "talkerId", "memberId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class TransferKeywordEntity(
    val scopeType: String,
    val talkerId: String,
    val memberId: String,
    val position: Int,
    val text: String,
)

@Entity(
    tableName = "moment_automation_keywords",
    primaryKeys = ["featureKind", "scopeType", "ownerId", "position"],
    foreignKeys = [ForeignKey(
        entity = MomentAutomationRuleEntity::class,
        parentColumns = ["featureKind", "scopeType", "ownerId"],
        childColumns = ["featureKind", "scopeType", "ownerId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class MomentAutomationKeywordEntity(
    val featureKind: String,
    val scopeType: String,
    val ownerId: String,
    val position: Int,
    val text: String,
)

@Entity(
    tableName = "moment_automation_content_types",
    primaryKeys = ["featureKind", "scopeType", "ownerId", "typeId"],
    foreignKeys = [ForeignKey(
        entity = MomentAutomationRuleEntity::class,
        parentColumns = ["featureKind", "scopeType", "ownerId"],
        childColumns = ["featureKind", "scopeType", "ownerId"],
        onDelete = ForeignKey.CASCADE,
    )],
)
data class MomentAutomationContentTypeEntity(
    val featureKind: String,
    val scopeType: String,
    val ownerId: String,
    val typeId: Int,
)
