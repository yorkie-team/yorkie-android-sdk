/*
 * Copyright 2025 The Yorkie Authors. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.yorkie.core

import java.util.Date

/**
 * Represents a document revision for version management.
 * Stores a snapshot of document content at a specific point in time,
 * enabling rollback, audit, and version history tracking.
 */
public data class RevisionSummary @JvmOverloads constructor(
    /** Unique identifier of the revision. */
    val id: String,
    /** User-friendly name for this revision. */
    val label: String,
    /** Detailed explanation of this revision. */
    val description: String,
    /** Serialized document content (JSON) at this revision point. */
    val snapshot: String,
    /** Time when this revision was created. */
    val createdAt: Date,
    /**
     * Server sequence of the last change included in this revision's snapshot. Together with
     * [epoch], it anchors the revision in the document's change history: changes after this
     * revision are those with a larger server sequence within the same [epoch].
     *
     * It is 0 for revisions created by a server older than v0.7.32, which did not record the
     * anchor.
     */
    val serverSeq: Long = 0,
    /**
     * Compaction epoch of the document when this revision was taken. A [serverSeq] is only
     * meaningful within its epoch: once the document is compacted, the epoch changes and the
     * history before it is gone.
     *
     * It is 0 for revisions created by a server older than v0.7.32.
     */
    val epoch: Long = 0,
) {
    /**
     * Keeps the `copy` of releases before v0.7.32, and its `copy$default`, for callers compiled
     * against them. It is hidden from source, where the generated `copy` is used.
     */
    @Deprecated("Kept for binary compatibility.", level = DeprecationLevel.HIDDEN)
    public fun copy(
        id: String = this.id,
        label: String = this.label,
        description: String = this.description,
        snapshot: String = this.snapshot,
        createdAt: Date = this.createdAt,
    ): RevisionSummary = copy(
        id = id,
        label = label,
        description = description,
        snapshot = snapshot,
        createdAt = createdAt,
        serverSeq = serverSeq,
        epoch = epoch,
    )
}
