/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.data.app.Design
import me.kavishdevar.librepods.data.app.DesignSystem
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.design.LibrePodsTheme
import me.kavishdevar.librepods.presentation.design.LocalDesign
import me.kavishdevar.librepods.presentation.icons.richText
import kotlin.io.encoding.ExperimentalEncodingApi

@Composable
fun AboutCard(
    modelName: String,
    actualModel: String,
    serialNumbers: List<String>,
    version: String?,
    navigateToVersion: () -> Unit
) {
    val design = LocalDesign.current

    val serialEntries = buildList {
        serialNumbers.getOrNull(0)?.takeIf { it.isNotBlank() }?.let { add(richText(it)) }
        serialNumbers.getOrNull(1)?.takeIf { it.isNotBlank() }?.let { add(richText("\\icon{LeftCircleFill} $it")) }
        serialNumbers.getOrNull(2)?.takeIf { it.isNotBlank() }?.let { add(richText("\\icon{RightCircleFill} $it")) }
        if (isEmpty()) add(richText(""))
    }

    val serialNumber = remember(serialEntries.size) { mutableIntStateOf(0) }

    StyledList(title = stringResource(R.string.about)) {
        styledListItem(
            contentText = stringResource(R.string.model_name),
            supportingText = modelName
        )

        styledListItem(
            contentText = stringResource(R.string.model_number),
            supportingText = actualModel
        )

        styledListItem(
            contentText = stringResource(R.string.serial_number),
            supportingContent = {
                val entry = serialEntries[serialNumber.intValue.coerceIn(0, serialEntries.lastIndex)]
                Text(
                    text = entry.text,
                    inlineContent = entry.inlineContent,
                    style = if (design.system == DesignSystem.Apple) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(0.7f),
                )
            },
            onClick = if (serialEntries.size > 1) {
                { serialNumber.intValue = (serialNumber.intValue + 1) % serialEntries.size }
            } else null
        )

        if (version != null) {
            styledListItem(
                contentText = stringResource(R.string.version),
                supportingText = version,
                onClick = navigateToVersion,
            )
        } else {
            styledListItem(
                contentText = stringResource(R.string.version),
                onClick = navigateToVersion,
            )
        }
    }
}

@Preview
@Composable
fun AboutCardPreview() {
    LibrePodsTheme(
        design = Design(
            system = DesignSystem.Apple
        )
    ) {
        AboutCard(
            modelName = "AirPods Pro",
            actualModel = "A2084",
            serialNumbers = listOf("123456789", "987654321", "567890123"),
            version = "9141234",
            navigateToVersion = {}
        )
    }
}
