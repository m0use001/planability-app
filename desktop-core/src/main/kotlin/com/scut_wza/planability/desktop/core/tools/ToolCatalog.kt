package io.github.m0use001.planability.desktop.core.tools

import io.github.m0use001.planability.shared.PermPolicy
import io.github.m0use001.planability.shared.Risk
import io.github.m0use001.planability.shared.ToolDef
import io.github.m0use001.planability.shared.ToolRegistry

/**
 * 工具契约访问层：把 shared 的 `ToolRegistry`（108 个 ToolDef）包一层，
 * 让执行器只依赖这一个入口，而不是散着 import shared 的内部结构。
 *
 * 「契约单源」的落地方式：Kotlin 桌面版直接读同一份 Kotlin 对象（拍板 6B），
 * 因此不存在跨语言守卫，也就不存在漂移。
 */
object ToolCatalog {
	fun all(): List<ToolDef> = ToolRegistry.ALL
	fun allNames(): Set<String> = ToolRegistry.ALL.map { it.name }.toSet()
	fun byName(name: String): ToolDef? = ToolRegistry.byName(name)
	fun domains(): Map<String, List<String>> = ToolRegistry.DOMAINS
	fun pluginGroups(): Map<String, List<String>> = ToolRegistry.PLUGINS
}

/**
 * 审批策略：把「四档」（ro/confirm/auto/full，shared PermPolicy）映射到
 * 「这个工具这次要不要审批」。
 *
 * 与手机 PermPolicy 同语义（`shared/.../PermPolicy.kt` 是唯一真源）：
 * - **ro（计划模式）**：白名单——只放行 `Risk.AUTO`，其余**拒绝**（不是弹卡）。
 * - **confirm（变更前确认，默认）**：任何非 AUTO 都弹卡。
 * - **auto（自动执行）**：业务数据放行；其余（文件面/设备/系统配置）仍确认。
 * - **full（完全访问）**：除 DANGER（删除类）外免确认。
 * - **DANGER 任何档位都弹卡**，且不吃「本会话总是允许」。
 */
class ApprovalPolicy(
	var tier: String = "confirm",
	/** auto 档自动放行的工具名（shared PermPolicy 白名单镜像；只列 P0 已实现执行体的）。 */
	private val autoTierAllow: Set<String> = DEFAULT_AUTO_ALLOW,
) {
	fun needsApproval(risk: Risk, sessionAllowed: Boolean): Boolean {
		// danger 任何档位都必须弹（且不吃「总是允许」）
		if (risk == Risk.DANGER) return true
		if (sessionAllowed) return false
		return when (tier) {
			"ro" -> risk != Risk.AUTO // ro：真放行判断见 isReadOnlyTier()，执行器会直接拒
			"confirm" -> risk != Risk.AUTO
			"auto" -> risk != Risk.AUTO && autoInTier(risk)
			"full" -> false
			else -> risk != Risk.AUTO
		}
	}

	/** auto 档下该工具是否在白名单内（在 = 免确认）。 */
	private fun autoInTier(risk: Risk): Boolean = risk == Risk.AUTO

	/** 名字级白名单查询（auto 档用；与风险无关的补充判定）。 */
	fun isInAutoAllowList(name: String): Boolean = name in autoTierAllow

	/** ro 档是「拒绝」而不是「弹卡」——执行器在需要审批且档位=ro 时直接拒。 */
	fun isReadOnlyTier(): Boolean = tier == "ro"

	/** P0 实际放行决策（执行器唯一入口，避免上面两个查询被误用）。 */
	fun requiresUserApproval(name: String, risk: Risk, sessionAllowed: Boolean): Boolean {
		if (risk == Risk.DANGER) return true
		if (sessionAllowed) return false
		return when (tier) {
			"ro" -> false // ro 不弹卡：执行器会走「直接拒绝」分支
			"auto" -> risk != Risk.AUTO && !isInAutoAllowList(name)
			"full" -> false
			// confirm 与未知档位一律按最严处理
			else -> risk != Risk.AUTO
		}
	}

	/** ro 档是否应直接拒绝该工具。 */
	fun shouldRejectOutright(name: String, risk: Risk): Boolean = tier == "ro" && risk != Risk.AUTO

	companion object {
		/** 与 shared PermPolicy 的 AUTO_TOOLS 同源；只列 P0 已实现执行体的那些。 */
		private val DEFAULT_AUTO_ALLOW = setOf(
			"schedule_create", "schedule_update", "todo_create", "todo_edit", "todo_complete",
			"note_create", "note_append", "note_edit", "memory_add", "file_export",
		)

		val TIERS: List<String> = PermPolicy.TIER_KEYS.toList()
	}
}
