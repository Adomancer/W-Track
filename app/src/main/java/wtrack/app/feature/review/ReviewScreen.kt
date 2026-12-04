package wtrack.app.feature.review

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircleOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import wtrack.app.R
import wtrack.app.core.i18n.AppLocaleHelper
import wtrack.app.core.theme.WtrackTheme
import wtrack.app.core.theme.providerBrandStyle
import wtrack.app.core.theme.tabularNums
import wtrack.app.domain.model.CustomNumberLocale
import wtrack.app.domain.model.DomainTransactionType
import wtrack.app.domain.model.MoneyFormatter
import wtrack.app.domain.model.NeedsReviewItem
import wtrack.app.feature.common.ActionFeedbackBanner
import wtrack.app.feature.common.MoneyAmountTextField
import wtrack.app.feature.common.UiDateHelper
import wtrack.app.feature.common.WtrackTopBar
import wtrack.app.feature.common.exampleLabelRes
import wtrack.app.feature.common.isValidMoneyInput
import wtrack.app.feature.common.labelRes
import wtrack.integration.Direction
import wtrack.integration.ReviewReason

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ReviewScreen(
    viewModel: ReviewViewModel,
    onBack: (() -> Unit)? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val ext = WtrackTheme.colors
    var resolvingItem by remember { mutableStateOf<NeedsReviewItem?>(null) }
    var showConfirmDismissAll by remember { mutableStateOf(false) }

    val activeLocale = AppLocaleHelper.activeLocale(LocalContext.current)

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            WtrackTopBar(
                title = stringResource(R.string.review_title),
                onBack = onBack,
                trailing = {
                    if (state.items.size > 1) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            TextButton(onClick = viewModel::retryAll) {
                                Text(
                                    text = stringResource(R.string.review_retry_all),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                            TextButton(onClick = { showConfirmDismissAll = true }) {
                                Text(
                                    text = stringResource(R.string.review_dismiss_all),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (state.actionMessage != null) {
                item(key = "msg") {
                    ActionFeedbackBanner(
                        message = state.actionMessage!!,
                        onDismiss = viewModel::clearMessage,
                    )
                }
            }

            if (state.items.isEmpty()) {
                item(key = "empty") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 64.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CheckCircleOutline,
                                contentDescription = null,
                                tint = ext.inflow,
                                modifier = Modifier.size(36.dp),
                            )
                            Text(
                                text = stringResource(R.string.review_all_caught_up),
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onBackground,
                            )
                            Text(
                                text = stringResource(R.string.review_empty_subtitle),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            } else {
                item(key = "count") {
                    Text(
                        text = pluralStringResource(
                            R.plurals.review_pending_count,
                            state.items.size,
                            state.items.size,
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                items(state.items, key = { it.id }) { item ->
                    val brand = providerBrandStyle(item.packageName)
                    val currency = item.draftCurrency ?: state.defaultCurrency
                    val amountLabel = item.draftAmountMinor?.let { amt ->
                        val signed = if (item.draftDirection == Direction.INFLOW) amt else -amt
                        MoneyFormatter.format(signed, currency, signed = true)
                    }

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, ext.divider),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = state.accounts.isNotEmpty()) { resolvingItem = item },
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = brand.displayName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onBackground,
                                    )
                                    Text(
                                        text = UiDateHelper.formatDateTime(item.postedAt, locale = activeLocale),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (amountLabel != null) {
                                    Text(
                                        text = amountLabel,
                                        style = MaterialTheme.typography.titleMedium.tabularNums(),
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (item.draftDirection == Direction.INFLOW) {
                                            ext.inflow
                                        } else {
                                            MaterialTheme.colorScheme.onBackground
                                        },
                                    )
                                } else {
                                    Text(
                                        text = stringResource(R.string.review_amount_needed),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = ext.warning,
                                    )
                                }
                            }

                            Text(
                                text = if (!item.payloadText.isNullOrBlank()) {
                                    "“${item.payloadText}”"
                                } else {
                                    stringResource(R.string.review_text_hidden)
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis,
                            )

                            HorizontalDivider(color = ext.divider)

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Button(
                                    enabled = state.accounts.isNotEmpty(),
                                    onClick = { resolvingItem = item },
                                    shape = RoundedCornerShape(999.dp),
                                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.review_details_title),
                                        style = MaterialTheme.typography.labelLarge,
                                    )
                                }
                                Spacer(Modifier.weight(1f))
                                TextButton(onClick = { viewModel.retry(item.id) }) {
                                    Text(stringResource(R.string.action_retry))
                                }
                                if (!item.payloadText.isNullOrBlank()) {
                                    TextButton(onClick = { viewModel.ignoreAndMuteSimilar(item) }) {
                                        Text(
                                            text = stringResource(R.string.review_always_ignore),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                TextButton(onClick = { viewModel.ignore(item.id) }) {
                                    Text(
                                        text = stringResource(R.string.action_ignore),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showConfirmDismissAll) {
        AlertDialog(
            onDismissRequest = { showConfirmDismissAll = false },
            title = { Text(stringResource(R.string.review_dismiss_all_title)) },
            text = {
                Text(
                    pluralStringResource(
                        R.plurals.review_dismiss_all_message,
                        state.items.size,
                        state.items.size,
                    ),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showConfirmDismissAll = false
                        viewModel.ignoreAll()
                    },
                ) {
                    Text(
                        text = stringResource(R.string.review_dismiss_all),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirmDismissAll = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    if (resolvingItem != null && state.accounts.isNotEmpty()) {
        val item = resolvingItem!!
        val initialAccountId = item.draftAccountId ?: state.accounts.first().id
        val initialCurrency = item.draftCurrency
            ?: state.accounts.firstOrNull { it.id == initialAccountId }?.currency
            ?: state.defaultCurrency
        val initialAmount = item.draftAmountMinor?.let { MoneyFormatter.formatForInput(it, initialCurrency) }.orEmpty()
        var selectedAccountId by remember(item.id) { mutableLongStateOf(initialAccountId) }
        var amountInput by remember(item.id) { mutableStateOf(initialAmount) }
        var currencyInput by remember(item.id) { mutableStateOf(initialCurrency) }
        var direction by remember(item.id) { mutableStateOf(item.draftDirection ?: Direction.OUTFLOW) }
        var type by remember(item.id) { mutableStateOf(item.draftType ?: DomainTransactionType.PURCHASE) }
        var description by remember(item.id) { mutableStateOf(item.draftDescription ?: item.draftMerchantRaw.orEmpty()) }
        var categoryId by remember(item.id) { mutableStateOf<Long?>(null) }
        var rememberHint by remember(item.id) { mutableStateOf(!item.draftAccountHint.isNullOrBlank()) }
        val patternSuggestion = remember(item.id, currencyInput) {
            viewModel.generatePatternSuggestion(item, item.draftMerchantRaw ?: description, currencyInput)
        }
        var rememberPattern by remember(item.id) {
            mutableStateOf(item.reviewReason == ReviewReason.UNKNOWN_FORMAT && patternSuggestion != null)
        }
        var patternInput by remember(item.id) {
            mutableStateOf(patternSuggestion?.templatePattern.orEmpty())
        }
        var patternLocale by remember(item.id) {
            mutableStateOf(patternSuggestion?.numberLocale ?: CustomNumberLocale.INDONESIAN)
        }

        ModalBottomSheet(
            onDismissRequest = { resolvingItem = null },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.review_details_title), style = MaterialTheme.typography.titleLarge)

                Text(stringResource(R.string.label_account), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    state.accounts.forEach { acc ->
                        FilterChip(
                            selected = selectedAccountId == acc.id,
                            onClick = {
                                selectedAccountId = acc.id
                                currencyInput = acc.currency
                            },
                            label = { Text(acc.name) },
                        )
                    }
                }

                MoneyAmountTextField(
                    value = amountInput,
                    onValueChange = { amountInput = it },
                    currency = currencyInput,
                    label = stringResource(R.string.activity_amount_label, currencyInput),
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(stringResource(R.string.label_direction), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Direction.entries.forEach { d ->
                        FilterChip(
                            selected = direction == d,
                            onClick = {
                                direction = d
                                if (d == Direction.OUTFLOW && type == DomainTransactionType.REFUND) {
                                    type = DomainTransactionType.OTHER
                                }
                            },
                            label = { Text(stringResource(d.labelRes())) },
                        )
                    }
                }

                Text(stringResource(R.string.label_type), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    DomainTransactionType.entries
                        .filter { it != DomainTransactionType.ADJUSTMENT }
                        .filter { it != DomainTransactionType.REFUND || direction == Direction.INFLOW }
                        .forEach { t ->
                            FilterChip(
                                selected = type == t,
                                onClick = { type = t },
                                label = { Text(stringResource(t.labelRes())) },
                            )
                        }
                }

                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(stringResource(R.string.activity_merchant_desc_label)) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth(),
                )

                Text(stringResource(R.string.label_category), style = MaterialTheme.typography.labelLarge)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    state.categories.take(8).forEach { cat ->
                        FilterChip(
                            selected = categoryId == cat.id,
                            onClick = { categoryId = if (categoryId == cat.id) null else cat.id },
                            label = { Text(cat.name) },
                        )
                    }
                }

                if (!item.draftAccountHint.isNullOrBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = rememberHint, onCheckedChange = { rememberHint = it })
                        Text(
                            text = stringResource(R.string.review_remember_hint, item.draftAccountHint),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }

                if (item.payloadBody != null || item.payloadText != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = rememberPattern,
                            onCheckedChange = { checked ->
                                rememberPattern = checked
                                if (checked && patternInput.isBlank() && patternSuggestion != null) {
                                    patternInput = patternSuggestion.templatePattern
                                    patternLocale = patternSuggestion.numberLocale
                                }
                            },
                        )
                        Text(
                            text = stringResource(R.string.review_remember_format),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (rememberPattern) {
                        OutlinedTextField(
                            value = patternInput,
                            onValueChange = { patternInput = it },
                            label = { Text(stringResource(R.string.review_pattern_template)) },
                            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            FilterChip(
                                selected = patternLocale == CustomNumberLocale.INDONESIAN,
                                onClick = { patternLocale = CustomNumberLocale.INDONESIAN },
                                label = { Text(stringResource(CustomNumberLocale.INDONESIAN.exampleLabelRes())) },
                            )
                            FilterChip(
                                selected = patternLocale == CustomNumberLocale.ENGLISH,
                                onClick = { patternLocale = CustomNumberLocale.ENGLISH },
                                label = { Text(stringResource(CustomNumberLocale.ENGLISH.exampleLabelRes())) },
                            )
                        }
                    }
                }

                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Button(
                        enabled = isValidMoneyInput(amountInput, currencyInput) &&
                            (!rememberPattern || patternInput.isNotBlank()),
                        onClick = {
                            resolvingItem = null
                            viewModel.saveResolved(
                                item = item,
                                accountId = selectedAccountId,
                                amountMajorInput = amountInput,
                                currency = currencyInput,
                                direction = direction,
                                type = type,
                                description = description,
                                categoryId = categoryId,
                                rememberAccountHint = rememberHint,
                                rememberPattern = rememberPattern,
                                customTemplatePattern = patternInput.takeIf { rememberPattern },
                                customNumberLocale = patternLocale,
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(52.dp),
                        shape = RoundedCornerShape(999.dp),
                    ) { Text(stringResource(R.string.action_confirm), style = MaterialTheme.typography.titleMedium) }
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        TextButton(onClick = {
                            resolvingItem = null
                            viewModel.retry(item.id)
                        }) { Text(stringResource(R.string.action_retry)) }
                        TextButton(onClick = {
                            resolvingItem = null
                            viewModel.ignore(item.id)
                        }) { Text(stringResource(R.string.action_ignore), color = MaterialTheme.colorScheme.error) }
                    }
                }
            }
        }
    }
}
