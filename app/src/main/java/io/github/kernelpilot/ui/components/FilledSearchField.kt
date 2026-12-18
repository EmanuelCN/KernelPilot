package io.github.kernelpilot.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.delete
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.computedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import io.github.kernelpilot.R
import io.github.kernelpilot.ui.theme.Space

// Keep the same prefix as String.take, including when a paste is inserted mid-string.
internal fun keepFirstCharacters(limit: Int) = InputTransformation {
    if (length > limit) delete(limit, length)
}

@Composable
internal fun FilledSearchField(state: TextFieldState, hint: String, inputTransformation: InputTransformation? = null) {
    val empty = remember(state) { computedStateOf { state.text.isEmpty() } }.value
    val colors = MaterialTheme.colorScheme
    TextField(
        state = state, inputTransformation = inputTransformation,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.gutter),
        lineLimits = TextFieldLineLimits.SingleLine, placeholder = { Text(hint) },
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = if (empty) null else {
            { IconButton(onClick = { state.clearText() }) { Icon(Icons.Rounded.Close, stringResource(R.string.search_clear)) } }
        },
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = colors.surfaceContainerHigh,
            unfocusedContainerColor = colors.surfaceContainerHigh,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
    )
}
