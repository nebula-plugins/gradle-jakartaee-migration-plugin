/*
 * Copyright 2022 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package com.netflix.gradle.jakartaee.artifacts

import java.io.Serializable

internal data class ArtifactCoordinate @JvmOverloads constructor(
    val group: String,
    val name: String,
    val moduleName: String = group
) : Serializable {
    val notation = "${group}:${name}"

    override fun toString() = notation

    // Module metadata must not affect dependency identity or coordinate-keyed lookups.
    override fun equals(other: Any?): Boolean = other is ArtifactCoordinate && group == other.group && name == other.name

    override fun hashCode(): Int = 31 * group.hashCode() + name.hashCode()

    fun withVersion(version: String) = ArtifactVersionCoordinate(this, ArtifactVersion(version))

    fun withVersion(version: ArtifactVersion) = ArtifactVersionCoordinate(this, version)
}
