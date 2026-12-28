package com.example.a2.link

import com.example.a2.care.CareRepository

/**
 * What the phone does with a skin-care or supplements request from the desktop: the desktop's earlier record is folded in first (once,
 * when the two are joined), then its changes are made — each one only if the phone hasn't changed the same thing since the moment the
 * desktop made it ([LinkCareRequest.madeAtMillis]) — and the answer is the record as the phone now holds it. A plain function of the
 * repository, so it is unit-tested; the Desktop link host just calls it.
 */
fun handleCareRequest(repository: CareRepository, request: LinkCareRequest, onBreak: (habitId: Long, days: Int, madeAtMillis: Long) -> Unit = { _, _, _ -> }): LinkEditReply {
    request.mergeCare?.let { repository.mergeIn(it) }
    if (request.commands.isNotEmpty()) repository.apply(request.commands, request.madeAtMillis)
    // A break is kept with the Vitality settings, not in the care record (which ignores the command).
    request.commands.filter { it.op == LINK_OP_HABIT_BREAK }.forEach { command -> command.name?.toLongOrNull()?.let { onBreak(it, command.count ?: 0, request.madeAtMillis) } }
    return LinkEditReply(ok = true, care = repository.wire())
}
