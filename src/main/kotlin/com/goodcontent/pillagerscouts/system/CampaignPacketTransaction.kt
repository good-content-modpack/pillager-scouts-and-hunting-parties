package com.goodcontent.pillagerscouts.system

internal data class CampaignPacketResult(val inserted: Int, val rejection: String? = null, val error: RuntimeException? = null)

/** The transaction owns only the newly constructed packet, never members found on a retry. */
internal fun <I, M : Any> insertCampaignPacket(
    inputs: List<I>,
    create: (I) -> M?,
    prepare: (I, M) -> Boolean,
    approachLoaded: () -> Boolean,
    insert: (M) -> Boolean,
    discard: (M) -> Unit,
): CampaignPacketResult {
    val prepared = ArrayList<M>(inputs.size)
    var stage = "recruit_creation_failed"
    var committed = false
    try {
        for (input in inputs) {
            stage = "recruit_creation_failed"
            val mob = create(input) ?: return CampaignPacketResult(0, stage)
            prepared += mob
            stage = "recruit_preparation_failed"
            if (!prepare(input, mob)) return CampaignPacketResult(0, stage)
        }
        stage = "preparation_rollback"
        if (!approachLoaded()) return CampaignPacketResult(0, stage)
        stage = "member_insertion_rollback"
        for (mob in prepared) if (!insert(mob)) return CampaignPacketResult(0, stage)
        stage = "loaded_boundary_rollback"
        if (!approachLoaded()) return CampaignPacketResult(0, stage)
        committed = true
        return CampaignPacketResult(prepared.size)
    } catch (error: RuntimeException) {
        return CampaignPacketResult(0, stage, error)
    } finally {
        if (!committed) {
            var rollbackFailure: RuntimeException? = null
            for (mob in prepared.asReversed()) {
                try {
                    discard(mob)
                } catch (error: RuntimeException) {
                    if (rollbackFailure == null) rollbackFailure = error
                    else if (rollbackFailure !== error) rollbackFailure.addSuppressed(error)
                }
            }
            // An unremovable partial packet is not an ordinary rejection that can be retried safely.
            rollbackFailure?.let { throw it }
        }
    }
}
