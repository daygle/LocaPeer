package com.locapeer.circles

import com.locapeer.data.entity.CircleEntity

/** The name and member set the circle editor fills in once, from the loaded circle. */
internal data class CircleEditSeed(val name: String, val members: Set<String>)

/**
 * What [CircleEditScreen] should fill in, or null when there is nothing to fill in yet.
 *
 * The circle row and the member list arrive as two separate queries, so the circle can load
 * first. Seeding from the placeholder empty list would show a circle that has members as one
 * with none, and a save from that state removes everyone - so an unloaded member list must not
 * seed at all. A circle whose members really are gone still seeds an empty set, because the
 * query has answered.
 */
internal fun circleEditSeed(
    isEdit: Boolean,
    alreadySeeded: Boolean,
    circle: CircleEntity?,
    members: List<String>?
): CircleEditSeed? {
    if (!isEdit || alreadySeeded || circle == null || members == null) return null
    return CircleEditSeed(circle.name, members.toSet())
}

/** Who may use the editor. [LOADING] until that is known, so an owner is never told they aren't. */
internal enum class CircleEditAccess { LOADING, EDIT, VIEW_ONLY }

/** [ownerMayEdit] is only an answer once the circle and, for one with an owner, our own key are here. */
internal fun circleEditAccess(
    isEdit: Boolean,
    circle: CircleEntity?,
    myPubkey: String,
    ownerMayEdit: Boolean
): CircleEditAccess = when {
    !isEdit || ownerMayEdit -> CircleEditAccess.EDIT
    circle == null || myPubkey.isBlank() -> CircleEditAccess.LOADING
    else -> CircleEditAccess.VIEW_ONLY
}

/**
 * Whether the editor accepts changes. Creating a circle waits for nothing, but editing waits for
 * the seed: until the real membership has arrived the editor shows an unchecked list, and a save
 * from it would remove the members it never showed.
 */
internal fun circleEditEnabled(isEdit: Boolean, seeded: Boolean, ownerMayEdit: Boolean): Boolean =
    !isEdit || (seeded && ownerMayEdit)

/**
 * Whether the editor's fields can be saved. A circle needs someone in it, except one that everybody
 * has already left ([currentMembers] empty): its owner can still rename it. [currentMembers] is null
 * until the member list has loaded.
 */
internal fun circleEditSavable(
    isEdit: Boolean,
    name: String,
    selected: Set<String>,
    currentMembers: List<String>?
): Boolean = name.isNotBlank() && (selected.isNotEmpty() || (isEdit && currentMembers?.isEmpty() == true))
