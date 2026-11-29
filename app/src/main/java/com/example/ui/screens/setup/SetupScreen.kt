package com.example.ui.screens.setup

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.UtsavSetuApplication
import com.example.data.preferences.AppLanguage
import com.example.panchang.City
import com.example.panchang.RegionalTradition
import com.example.platform.audio.NinadaNeuralVoiceEngine
import com.example.platform.auth.AuthHelper
import com.example.platform.location.LocationCityResolver
import com.example.platform.notifications.ReminderScheduler
import com.example.ui.components.FestivalArtworkBanner
import com.example.ui.components.LiquidGlassSurface
import com.example.ui.components.TraditionChip
import com.example.ui.theme.LocalLiquidGlassTokens
import com.example.ui.theme.LocalUtsavStrings
import com.example.ui.theme.stringsForLanguage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun SetupScreen(
    viewModel: SetupViewModel,
    onSetupComplete: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()
    val glassTokens = LocalLiquidGlassTokens.current

    var languageDropdownExpanded by remember { mutableStateOf(false) }
    var cityDropdownExpanded by remember { mutableStateOf(false) }
    var hasPromptedNotificationPermission by remember { mutableStateOf(false) }
    var notificationsGranted by remember {
        mutableStateOf(
            ReminderScheduler.hasPostNotificationsPermission(context) &&
                ReminderScheduler.areNotificationsEnabledInSystem(context)
        )
    }

    // Refresh notification permission status if user returns from system settings
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsGranted = ReminderScheduler.hasPostNotificationsPermission(context) &&
                    ReminderScheduler.areNotificationsEnabledInSystem(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // Immediately compute localized strings for the currently selected language so switching
    // language on the Welcome/Language screen updates the entire UI with zero frame lag.
    val strings = remember(state.selectedLanguage) {
        Locale.setDefault(Locale.forLanguageTag(state.selectedLanguage.code))
        stringsForLanguage(state.selectedLanguage)
    }
    val stepTitles = strings.stepTitles

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        viewModel.detectCityFromLocation(context)
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        notificationsGranted = granted && ReminderScheduler.areNotificationsEnabledInSystem(context)
        if (granted) {
            viewModel.updateReminderPrefs(
                dayBefore = state.dayBeforeReminder,
                morningOf = true,
                muhuratStart = state.muhuratStartReminder
            )
        }
    }

    val requestOrOpenNotificationPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !ReminderScheduler.hasPostNotificationsPermission(context)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else if (!ReminderScheduler.areNotificationsEnabledInSystem(context)) {
            runCatching {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }.onFailure {
                runCatching {
                    val appSettingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(appSettingsIntent)
                }
            }
        }
    }

    // Automatically push system notification permission prompt when user enters Step 4 (Notifications)
    LaunchedEffect(state.currentStep) {
        if (state.currentStep == 4 &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !ReminderScheduler.hasPostNotificationsPermission(context) &&
            !hasPromptedNotificationPermission
        ) {
            hasPromptedNotificationPermission = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    BackHandler(enabled = state.currentStep > 0) {
        viewModel.previousStep()
    }

    val topCities = remember { City.TOP_CITIES }
    val additionalCities = remember { City.ALL_CITIES.filter { top -> topCities.none { it.id == top.id } } }

    val filteredCities = remember(state.citySearchQuery) {
        if (state.citySearchQuery.isBlank()) {
            emptyList()
        } else {
            City.searchCities(state.citySearchQuery.trim())
        }
    }

    val finishSetupAction: () -> Unit = {
        if (!"robolectric".equals(Build.FINGERPRINT, ignoreCase = true)) {
            val appScope = (context.applicationContext as? UtsavSetuApplication)?.appContainer?.applicationScope
            appScope?.launch(Dispatchers.IO) {
                runCatching {
                    NinadaNeuralVoiceEngine.getInstance(context.applicationContext)
                        .preloadActiveVoicesInBackground(
                            languageCode = state.selectedLanguage.code,
                            gender = "MALE"
                        )
                }
            }
        }
        viewModel.completeSetup(onSetupComplete)
    }

    CompositionLocalProvider(LocalUtsavStrings provides strings) {
        Surface(
            modifier = Modifier
                .fillMaxSize()
                .testTag("setup_screen"),
            color = MaterialTheme.colorScheme.background
        ) {
            if (state.currentStep == 0) {
                WelcomeComposition(
                    state = state,
                    strings = strings,
                    onGetStarted = { viewModel.nextStep() },
                    onSelectLanguage = { viewModel.selectLanguage(it) }
                )
            } else {
                // Swipe-based 4-Step Setup Wizard (1. Language, 2. Your City, 3. Tradition, 4. Notifications)
                val pagerState = rememberPagerState(
                    initialPage = (state.currentStep - 1).coerceIn(0, 3),
                    pageCount = { 4 }
                )

                LaunchedEffect(state.currentStep) {
                    val targetPage = (state.currentStep - 1).coerceIn(0, 3)
                    if (pagerState.currentPage != targetPage) {
                        pagerState.animateScrollToPage(targetPage)
                    }
                }

                LaunchedEffect(pagerState.settledPage) {
                    val settledStep = pagerState.settledPage + 1
                    if (state.currentStep in 1..4 && state.currentStep != settledStep) {
                        viewModel.setStep(settledStep)
                    }
                }

                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Column(
                        modifier = Modifier
                            .widthIn(max = 720.dp)
                            .fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        // Header Artwork Banner with Back Button & Step Title
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(188.dp)
                        ) {
                            FestivalArtworkBanner(
                                festivalId = "welcome_utsavsetu",
                                modifier = Modifier.fillMaxSize(),
                                isHeroBackground = true
                            )

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .statusBarsPadding()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                horizontalArrangement = Arrangement.Start,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                LiquidGlassSurface(
                                    cornerRadius = 18.dp,
                                    elevation = 4.dp,
                                    onClick = { viewModel.previousStep() },
                                    modifier = Modifier.testTag("setup_top_back_pill")
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                            contentDescription = "Previous step",
                                            tint = MaterialTheme.colorScheme.onSurface,
                                            modifier = Modifier.size(18.dp)
                                        )
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text(
                                            text = "Step ${state.currentStep}/4",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }

                            LiquidGlassSurface(
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(horizontal = 20.dp, vertical = 10.dp)
                                    .fillMaxWidth(),
                                cornerRadius = 22.dp,
                                elevation = 8.dp
                            ) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text(
                                        text = "ॐ · UTSAVSETU · SETUP",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = glassTokens.decorativeGold,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = stepTitles.getOrElse(state.currentStep) { "Preferences" },
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.testTag("setup_header_step_title")
                                    )
                                }
                            }
                        }

                        // Interactive 4-Step Progress Pills (tap or swipe between steps)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            (1..4).forEach { stepIndex ->
                                val isSelected = state.currentStep == stepIndex
                                val isDone = stepIndex < state.currentStep
                                val title = stepTitles.getOrElse(stepIndex) { "Step $stepIndex" }
                                Surface(
                                    onClick = { viewModel.setStep(stepIndex) },
                                    shape = RoundedCornerShape(12.dp),
                                    color = when {
                                        isSelected -> MaterialTheme.colorScheme.primary
                                        isDone -> MaterialTheme.colorScheme.primary.copy(alpha = 0.18f)
                                        else -> glassTokens.solidElevatedContainer
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(34.dp)
                                        .testTag("setup_step_pill_$stepIndex")
                                ) {
                                    Box(
                                        contentAlignment = Alignment.Center,
                                        modifier = Modifier.padding(horizontal = 4.dp)
                                    ) {
                                        Text(
                                            text = "$stepIndex. $title",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }

                        // Swipe Pager Dots Indicator
                        Row(
                            modifier = Modifier.padding(bottom = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            (0 until 4).forEach { pageIndex ->
                                val isCurrent = pagerState.currentPage == pageIndex
                                Box(
                                    modifier = Modifier
                                        .height(6.dp)
                                        .width(if (isCurrent) 22.dp else 6.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (isCurrent) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.outlineVariant
                                        )
                                )
                            }
                        }

                        // Swipeable HorizontalPager for Steps 1..4
                        HorizontalPager(
                            state = pagerState,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .testTag("setup_pager")
                        ) { page ->
                            val pageScrollState = rememberScrollState()
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(pageScrollState)
                                    .padding(horizontal = 20.dp, vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                when (page) {
                                    0 -> {
                                        // Step 1: Language Selection via Dropdown ONLY (no radio button list)
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(20.dp),
                                            colors = CardDefaults.cardColors(containerColor = glassTokens.solidCardContainer),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                        ) {
                                            Column(modifier = Modifier.padding(18.dp)) {
                                                Text(
                                                    text = strings.stepLanguageTitle,
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                Spacer(modifier = Modifier.height(4.dp))
                                                Text(
                                                    text = strings.stepLanguageSubtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Spacer(modifier = Modifier.height(14.dp))

                                                ExposedDropdownMenuBox(
                                                    expanded = languageDropdownExpanded,
                                                    onExpandedChange = { languageDropdownExpanded = !languageDropdownExpanded },
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .testTag("setup_language_dropdown")
                                                ) {
                                                    OutlinedTextField(
                                                        value = "${state.selectedLanguage.nativeName} · ${state.selectedLanguage.englishName}",
                                                        onValueChange = {},
                                                        readOnly = true,
                                                        singleLine = true,
                                                        label = { Text(stepTitles.getOrElse(1) { "Language" }) },
                                                        leadingIcon = {
                                                            Icon(
                                                                imageVector = Icons.Default.Language,
                                                                contentDescription = null,
                                                                tint = MaterialTheme.colorScheme.primary
                                                            )
                                                        },
                                                        trailingIcon = {
                                                            ExposedDropdownMenuDefaults.TrailingIcon(
                                                                expanded = languageDropdownExpanded
                                                            )
                                                        },
                                                        shape = RoundedCornerShape(14.dp),
                                                        colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                                                        modifier = Modifier
                                                            .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                                            .fillMaxWidth()
                                                            .testTag("setup_language_dropdown_field")
                                                    )

                                                    ExposedDropdownMenu(
                                                        expanded = languageDropdownExpanded,
                                                        onDismissRequest = { languageDropdownExpanded = false }
                                                    ) {
                                                        AppLanguage.values().forEach { lang ->
                                                            val isSelected = state.selectedLanguage == lang
                                                            DropdownMenuItem(
                                                                text = {
                                                                    Column {
                                                                        Text(
                                                                            text = "${lang.nativeName} · ${lang.englishName}",
                                                                            style = MaterialTheme.typography.bodyMedium,
                                                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium
                                                                        )
                                                                        Text(
                                                                            text = lang.sampleGreeting,
                                                                            style = MaterialTheme.typography.bodySmall,
                                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                                        )
                                                                    }
                                                                },
                                                                trailingIcon = if (isSelected) {
                                                                    {
                                                                        Icon(
                                                                            imageVector = Icons.Default.Check,
                                                                            contentDescription = null,
                                                                            tint = MaterialTheme.colorScheme.primary
                                                                        )
                                                                    }
                                                                } else null,
                                                                onClick = {
                                                                    viewModel.selectLanguage(lang)
                                                                    languageDropdownExpanded = false
                                                                },
                                                                modifier = Modifier.testTag("language_dropdown_item_${lang.code}")
                                                            )
                                                        }
                                                    }
                                                }

                                                Spacer(modifier = Modifier.height(14.dp))
                                                Surface(
                                                    shape = RoundedCornerShape(14.dp),
                                                    color = glassTokens.solidElevatedContainer,
                                                    modifier = Modifier.fillMaxWidth()
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(14.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Icon(
                                                            imageVector = Icons.Default.Translate,
                                                            contentDescription = null,
                                                            tint = glassTokens.decorativeGold,
                                                            modifier = Modifier.size(20.dp)
                                                        )
                                                        Spacer(modifier = Modifier.width(10.dp))
                                                        Column {
                                                            Text(
                                                                text = state.selectedLanguage.sampleGreeting,
                                                                style = MaterialTheme.typography.titleSmall,
                                                                fontWeight = FontWeight.Bold,
                                                                color = MaterialTheme.colorScheme.onSurface
                                                            )
                                                            Text(
                                                                text = strings.welcomeOfflineNote,
                                                                style = MaterialTheme.typography.bodySmall,
                                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    1 -> {
                                        // Step 2: City Selection (GPS Button + Searchable City Dropdown)
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(20.dp),
                                            colors = CardDefaults.cardColors(containerColor = glassTokens.solidCardContainer),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                        ) {
                                            Column(modifier = Modifier.padding(18.dp)) {
                                                Text(
                                                    text = strings.stepCityTitle,
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                Spacer(modifier = Modifier.height(4.dp))
                                                Text(
                                                    text = strings.stepCitySubtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Spacer(modifier = Modifier.height(12.dp))

                                                // GPS Location Detection Button (preserved)
                                                Button(
                                                    onClick = {
                                                        if (LocationCityResolver.hasLocationPermission(context)) {
                                                            viewModel.detectCityFromLocation(context)
                                                        } else {
                                                            locationPermissionLauncher.launch(
                                                                arrayOf(
                                                                    Manifest.permission.ACCESS_FINE_LOCATION,
                                                                    Manifest.permission.ACCESS_COARSE_LOCATION
                                                                )
                                                            )
                                                        }
                                                    },
                                                    enabled = !state.isDetectingLocation,
                                                    shape = RoundedCornerShape(14.dp),
                                                    colors = ButtonDefaults.buttonColors(
                                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                                    ),
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .height(48.dp)
                                                        .testTag("detect_location_gps_button")
                                                ) {
                                                    if (state.isDetectingLocation) {
                                                        CircularProgressIndicator(
                                                            modifier = Modifier.size(18.dp),
                                                            strokeWidth = 2.dp
                                                        )
                                                        Spacer(modifier = Modifier.width(8.dp))
                                                        Text(
                                                            text = strings.detectingLocationLabel,
                                                            style = MaterialTheme.typography.labelLarge,
                                                            fontWeight = FontWeight.Bold
                                                        )
                                                    } else {
                                                        Icon(
                                                            imageVector = Icons.Default.MyLocation,
                                                            contentDescription = null,
                                                            tint = MaterialTheme.colorScheme.primary,
                                                            modifier = Modifier.size(18.dp)
                                                        )
                                                        Spacer(modifier = Modifier.width(8.dp))
                                                        Text(
                                                            text = strings.useCurrentLocationGps,
                                                            style = MaterialTheme.typography.labelLarge,
                                                            fontWeight = FontWeight.Bold
                                                        )
                                                    }
                                                }

                                                if (state.locationStatusMessage != null) {
                                                    Spacer(modifier = Modifier.height(8.dp))
                                                    Surface(
                                                        shape = RoundedCornerShape(10.dp),
                                                        color = glassTokens.auspiciousGreen.copy(alpha = 0.14f),
                                                        modifier = Modifier.fillMaxWidth()
                                                    ) {
                                                        Row(
                                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                                            verticalAlignment = Alignment.CenterVertically
                                                        ) {
                                                            Icon(
                                                                imageVector = Icons.Default.LocationSearching,
                                                                contentDescription = null,
                                                                tint = glassTokens.auspiciousGreen,
                                                                modifier = Modifier.size(16.dp)
                                                            )
                                                            Spacer(modifier = Modifier.width(8.dp))
                                                            Text(
                                                                text = state.locationStatusMessage ?: "",
                                                                style = MaterialTheme.typography.labelSmall,
                                                                fontWeight = FontWeight.SemiBold,
                                                                color = MaterialTheme.colorScheme.onSurface
                                                            )
                                                        }
                                                    }
                                                }

                                                Spacer(modifier = Modifier.height(12.dp))

                                                // Dropdown-style City Selector Card (toggles searchable city dropdown)
                                                OutlinedCard(
                                                    onClick = { cityDropdownExpanded = !cityDropdownExpanded },
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .testTag("city_picker_card"),
                                                    shape = RoundedCornerShape(14.dp),
                                                    colors = CardDefaults.outlinedCardColors(
                                                        containerColor = glassTokens.solidElevatedContainer
                                                    ),
                                                    border = BorderStroke(
                                                        width = if (cityDropdownExpanded) 1.5.dp else 1.dp,
                                                        color = if (cityDropdownExpanded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant
                                                    )
                                                ) {
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(14.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.SpaceBetween
                                                    ) {
                                                        Row(
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            modifier = Modifier.weight(1f)
                                                        ) {
                                                            Icon(
                                                                imageVector = if (state.selectedCity.isLocationDetected) Icons.Default.MyLocation else Icons.Default.LocationOn,
                                                                contentDescription = null,
                                                                tint = MaterialTheme.colorScheme.primary
                                                            )
                                                            Spacer(modifier = Modifier.width(10.dp))
                                                            Column {
                                                                Text(
                                                                    text = "${strings.selectedCityPrefix}: ${state.selectedCity.name}",
                                                                    style = MaterialTheme.typography.titleSmall,
                                                                    fontWeight = FontWeight.Bold
                                                                )
                                                                Text(
                                                                    text = "${state.selectedCity.state} · ${String.format(Locale.US, "%.2f°N, %.2f°E", state.selectedCity.latitude, state.selectedCity.longitude)}",
                                                                    style = MaterialTheme.typography.bodySmall,
                                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                                )
                                                            }
                                                        }
                                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                                            Text(
                                                                text = strings.changeButton,
                                                                style = MaterialTheme.typography.labelMedium,
                                                                color = MaterialTheme.colorScheme.primary,
                                                                fontWeight = FontWeight.Bold
                                                            )
                                                            Spacer(modifier = Modifier.width(4.dp))
                                                            Icon(
                                                                imageVector = if (cityDropdownExpanded) Icons.Default.KeyboardArrowUp else Icons.Default.ArrowDropDown,
                                                                contentDescription = if (cityDropdownExpanded) "Collapse city dropdown" else "Expand city dropdown",
                                                                tint = MaterialTheme.colorScheme.primary
                                                            )
                                                        }
                                                    }
                                                }

                                                // Expandable Searchable City Dropdown List
                                                AnimatedVisibility(visible = cityDropdownExpanded) {
                                                    Surface(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(top = 8.dp)
                                                            .testTag("setup_city_dropdown_panel"),
                                                        shape = RoundedCornerShape(16.dp),
                                                        color = glassTokens.solidElevatedContainer,
                                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                                        tonalElevation = 4.dp
                                                    ) {
                                                        Column(modifier = Modifier.padding(12.dp)) {
                                                            OutlinedTextField(
                                                                value = state.citySearchQuery,
                                                                onValueChange = { viewModel.onCitySearchQueryChanged(it) },
                                                                placeholder = {
                                                                    Text(
                                                                        text = strings.citySearchPlaceholder,
                                                                        maxLines = 1,
                                                                        overflow = TextOverflow.Ellipsis
                                                                    )
                                                                },
                                                                leadingIcon = {
                                                                    Icon(Icons.Default.Search, contentDescription = null)
                                                                },
                                                                trailingIcon = {
                                                                    if (state.citySearchQuery.isNotEmpty()) {
                                                                        IconButton(onClick = { viewModel.onCitySearchQueryChanged("") }) {
                                                                            Icon(Icons.Default.Clear, contentDescription = "Clear city search")
                                                                        }
                                                                    }
                                                                },
                                                                singleLine = true,
                                                                shape = RoundedCornerShape(12.dp),
                                                                modifier = Modifier
                                                                    .fillMaxWidth()
                                                                    .testTag("city_search_input")
                                                            )

                                                            Spacer(modifier = Modifier.height(8.dp))

                                                            val displayCities = if (state.citySearchQuery.isNotBlank()) {
                                                                filteredCities
                                                            } else {
                                                                topCities + additionalCities
                                                            }

                                                            if (displayCities.isEmpty()) {
                                                                Text(
                                                                    text = "No matching city found. Try another spelling or use GPS above.",
                                                                    style = MaterialTheme.typography.bodySmall,
                                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                                    modifier = Modifier.padding(12.dp)
                                                                )
                                                            } else {
                                                                LazyColumn(
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .heightIn(max = 220.dp)
                                                                        .testTag("setup_city_dropdown_list"),
                                                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                                                ) {
                                                                    if (state.citySearchQuery.isBlank()) {
                                                                        item(key = "header_top_cities") {
                                                                            Text(
                                                                                text = strings.topCitiesHeader,
                                                                                style = MaterialTheme.typography.labelSmall,
                                                                                fontWeight = FontWeight.Bold,
                                                                                color = glassTokens.decorativeGold,
                                                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                                                            )
                                                                        }
                                                                        items(topCities, key = { "top_${it.id}" }) { city ->
                                                                            CityDropdownOptionRow(
                                                                                city = city,
                                                                                selected = state.selectedCity.id == city.id,
                                                                                onClick = {
                                                                                    viewModel.selectCity(city)
                                                                                    viewModel.onCitySearchQueryChanged("")
                                                                                    cityDropdownExpanded = false
                                                                                }
                                                                            )
                                                                        }
                                                                        item(key = "header_more_cities") {
                                                                            Text(
                                                                                text = strings.moreCitiesHeader,
                                                                                style = MaterialTheme.typography.labelSmall,
                                                                                fontWeight = FontWeight.Bold,
                                                                                color = glassTokens.decorativeGold,
                                                                                modifier = Modifier.padding(start = 8.dp, end = 8.dp, top = 8.dp, bottom = 4.dp)
                                                                            )
                                                                        }
                                                                        items(additionalCities, key = { "more_${it.id}" }) { city ->
                                                                            CityDropdownOptionRow(
                                                                                city = city,
                                                                                selected = state.selectedCity.id == city.id,
                                                                                onClick = {
                                                                                    viewModel.selectCity(city)
                                                                                    viewModel.onCitySearchQueryChanged("")
                                                                                    cityDropdownExpanded = false
                                                                                }
                                                                            )
                                                                        }
                                                                    } else {
                                                                        items(filteredCities, key = { "search_${it.id}" }) { city ->
                                                                            CityDropdownOptionRow(
                                                                                city = city,
                                                                                selected = state.selectedCity.id == city.id,
                                                                                onClick = {
                                                                                    viewModel.selectCity(city)
                                                                                    viewModel.onCitySearchQueryChanged("")
                                                                                    cityDropdownExpanded = false
                                                                                }
                                                                            )
                                                                        }
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    2 -> {
                                        // Step 3: Regional Tradition & Calendar Convention
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(20.dp),
                                            colors = CardDefaults.cardColors(containerColor = glassTokens.solidCardContainer),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                        ) {
                                            Column(modifier = Modifier.padding(18.dp)) {
                                                Text(
                                                    text = strings.stepTraditionTitle,
                                                    style = MaterialTheme.typography.titleMedium,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = MaterialTheme.colorScheme.onSurface
                                                )
                                                Spacer(modifier = Modifier.height(4.dp))
                                                Text(
                                                    text = strings.stepTraditionSubtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Spacer(modifier = Modifier.height(12.dp))

                                                FlowRow(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    RegionalTradition.values().forEach { tradition ->
                                                        val isSelected = state.selectedTraditions.contains(tradition)
                                                        TraditionChip(
                                                            tradition = tradition,
                                                            isSelected = isSelected,
                                                            onToggle = { viewModel.toggleTradition(tradition) }
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }

                                    else -> {
                                        // Step 4: Notifications Heading, System Permission Prompt, Reminders & Privacy
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(20.dp),
                                            colors = CardDefaults.cardColors(containerColor = glassTokens.solidCardContainer),
                                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                                        ) {
                                            Column(modifier = Modifier.padding(18.dp)) {
                                                Row(
                                                    verticalAlignment = Alignment.CenterVertically,
                                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                                ) {
                                                    Icon(
                                                        imageVector = Icons.Default.NotificationsActive,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.primary
                                                    )
                                                    Text(
                                                        text = strings.stepRemindersTitle,
                                                        style = MaterialTheme.typography.titleMedium,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = MaterialTheme.colorScheme.onSurface,
                                                        modifier = Modifier.testTag("setup_notifications_heading")
                                                    )
                                                }
                                                Spacer(modifier = Modifier.height(4.dp))
                                                Text(
                                                    text = strings.stepRemindersSubtitle,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                Spacer(modifier = Modifier.height(12.dp))

                                                // System Notification Permission Card & Allow CTA
                                                Surface(
                                                    shape = RoundedCornerShape(14.dp),
                                                    color = if (notificationsGranted) {
                                                        glassTokens.auspiciousGreen.copy(alpha = 0.14f)
                                                    } else {
                                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
                                                    },
                                                    border = BorderStroke(
                                                        1.dp,
                                                        if (notificationsGranted) glassTokens.auspiciousGreen.copy(alpha = 0.4f)
                                                        else MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
                                                    ),
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .testTag("setup_notification_permission_card")
                                                ) {
                                                    Row(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .padding(12.dp),
                                                        verticalAlignment = Alignment.CenterVertically,
                                                        horizontalArrangement = Arrangement.SpaceBetween
                                                    ) {
                                                        Row(
                                                            verticalAlignment = Alignment.CenterVertically,
                                                            modifier = Modifier.weight(1f)
                                                        ) {
                                                            Icon(
                                                                imageVector = if (notificationsGranted) Icons.Default.CheckCircle else Icons.Default.Notifications,
                                                                contentDescription = null,
                                                                tint = if (notificationsGranted) glassTokens.auspiciousGreen else MaterialTheme.colorScheme.primary,
                                                                modifier = Modifier.size(20.dp)
                                                            )
                                                            Spacer(modifier = Modifier.width(10.dp))
                                                            Text(
                                                                text = if (notificationsGranted) {
                                                                    "System notifications are enabled for festival & Muhurat alerts."
                                                                } else {
                                                                    "Allow system notifications so UtsavSetu can deliver festival & Muhurat alerts."
                                                                },
                                                                style = MaterialTheme.typography.bodySmall,
                                                                fontWeight = FontWeight.Medium,
                                                                color = MaterialTheme.colorScheme.onSurface
                                                            )
                                                        }
                                                        if (!notificationsGranted) {
                                                            Spacer(modifier = Modifier.width(8.dp))
                                                            Button(
                                                                onClick = requestOrOpenNotificationPermission,
                                                                shape = RoundedCornerShape(10.dp),
                                                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                                                modifier = Modifier.testTag("setup_request_notification_permission_button")
                                                            ) {
                                                                Text(
                                                                    text = "Allow",
                                                                    style = MaterialTheme.typography.labelMedium,
                                                                    fontWeight = FontWeight.Bold
                                                                )
                                                            }
                                                        }
                                                    }
                                                }

                                                Spacer(modifier = Modifier.height(10.dp))

                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(strings.dayBeforeReminderTitle, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                                        Text(strings.dayBeforeReminderDesc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                    Switch(
                                                        checked = state.dayBeforeReminder,
                                                        onCheckedChange = { enabled ->
                                                            if (enabled && !notificationsGranted) requestOrOpenNotificationPermission()
                                                            viewModel.updateReminderPrefs(enabled, state.morningOfReminder, state.muhuratStartReminder)
                                                        }
                                                    )
                                                }
                                                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(strings.festivalMorningReminderTitle, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                                        Text(strings.festivalMorningReminderDesc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                    Switch(
                                                        checked = state.morningOfReminder,
                                                        onCheckedChange = { enabled ->
                                                            if (enabled && !notificationsGranted) requestOrOpenNotificationPermission()
                                                            viewModel.updateReminderPrefs(state.dayBeforeReminder, enabled, state.muhuratStartReminder)
                                                        }
                                                    )
                                                }
                                                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                                                Row(
                                                    modifier = Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(strings.muhuratStartReminderTitle, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                                                        Text(strings.muhuratStartReminderDesc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                                    }
                                                    Switch(
                                                        checked = state.muhuratStartReminder,
                                                        onCheckedChange = { enabled ->
                                                            if (enabled && !notificationsGranted) requestOrOpenNotificationPermission()
                                                            viewModel.updateReminderPrefs(state.dayBeforeReminder, state.morningOfReminder, enabled)
                                                        }
                                                    )
                                                }
                                            }
                                        }

                                        // Privacy & DPDP Notice
                                        Card(
                                            modifier = Modifier.fillMaxWidth(),
                                            shape = RoundedCornerShape(16.dp),
                                            colors = CardDefaults.cardColors(containerColor = glassTokens.solidElevatedContainer),
                                            border = BorderStroke(1.dp, glassTokens.auspiciousGreen.copy(alpha = 0.35f))
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(16.dp),
                                                verticalAlignment = Alignment.Top
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Default.Security,
                                                    contentDescription = null,
                                                    tint = glassTokens.auspiciousGreen,
                                                    modifier = Modifier.size(22.dp)
                                                )
                                                Spacer(modifier = Modifier.width(12.dp))
                                                Column {
                                                    Text(
                                                        text = "DPDP Privacy & Offline-First Guarantee",
                                                        style = MaterialTheme.typography.titleSmall,
                                                        fontWeight = FontWeight.Bold,
                                                        color = MaterialTheme.colorScheme.onSurface
                                                    )
                                                    Spacer(modifier = Modifier.height(4.dp))
                                                    Text(
                                                        text = "Core Panchang and festival guides work 100% offline. Location is only read on-demand when you tap 'Use Current Location'.",
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                            }
                                        }

                                        // Optional Google Sign-In
                                        OutlinedButton(
                                            onClick = {
                                                viewModel.setSigningIn(true)
                                                AuthHelper.signInWithGoogle(
                                                    context = context,
                                                    scope = coroutineScope,
                                                    onSuccess = { viewModel.setSigningIn(false) },
                                                    onError = { error -> viewModel.setAuthError(error) },
                                                    onCancelled = { viewModel.setSigningIn(false) }
                                                )
                                            },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(50.dp)
                                                .testTag("google_signin_button"),
                                            shape = RoundedCornerShape(14.dp),
                                            enabled = !state.isSigningIn
                                        ) {
                                            if (state.isSigningIn) {
                                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                                            } else {
                                                Text(
                                                    text = "Optional: Sign in with Google for Cloud Sync",
                                                    style = MaterialTheme.typography.labelLarge
                                                )
                                            }
                                        }

                                        if (state.authError != null) {
                                            Text(
                                                text = state.authError ?: "",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error
                                            )
                                        }
                                    }
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                            }
                        }

                        // Fixed Bottom Navigation Controls (Back + Next / Finish)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .navigationBarsPadding()
                                .padding(horizontal = 20.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            OutlinedButton(
                                onClick = { viewModel.previousStep() },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp)
                                    .testTag("wizard_back_button"),
                                shape = RoundedCornerShape(16.dp)
                            ) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(strings.backButton, fontWeight = FontWeight.SemiBold)
                            }

                            if (state.currentStep < 4) {
                                Button(
                                    onClick = { viewModel.nextStep() },
                                    modifier = Modifier
                                        .weight(1.5f)
                                        .height(52.dp)
                                        .testTag("wizard_next_button"),
                                    shape = RoundedCornerShape(16.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                                ) {
                                    Text(
                                        text = "${strings.nextPrefix}: ${stepTitles.getOrElse(state.currentStep + 1) { "" }}",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
                                }
                            } else {
                                Button(
                                    onClick = finishSetupAction,
                                    modifier = Modifier
                                        .weight(1.5f)
                                        .height(52.dp)
                                        .testTag("continue_button"),
                                    shape = RoundedCornerShape(16.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = MaterialTheme.colorScheme.primary,
                                        contentColor = MaterialTheme.colorScheme.onPrimary
                                    )
                                ) {
                                    Text(
                                        text = strings.getStartedEnter,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CityDropdownOptionRow(
    city: City,
    selected: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(
                if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                else Color.Transparent
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp)
            .testTag("city_dropdown_item_${city.id}"),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = city.name,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = city.state,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (selected) {
            Icon(
                imageVector = Icons.Default.Check,
                contentDescription = "Selected city",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun WelcomeComposition(
    state: SetupUiState,
    strings: com.example.ui.theme.UtsavStrings,
    onGetStarted: () -> Unit,
    onSelectLanguage: (AppLanguage) -> Unit
) {
    val glassTokens = LocalLiquidGlassTokens.current
    var languageMenuExpanded by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("welcome_composition")
    ) {
        // Full-screen cinematic cultural backdrop artwork
        FestivalArtworkBanner(
            festivalId = "welcome_utsavsetu",
            modifier = Modifier.fillMaxSize(),
            isHeroBackground = true
        )

        // Top Status Bar: UtsavSetu Identity + Language Selector Dropdown
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text(
                    text = "UtsavSetu",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )
                Text(
                    text = "वैदिक उत्सव एवं पंचांग",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.85f)
                )
            }

            Box {
                LiquidGlassSurface(
                    cornerRadius = 20.dp,
                    elevation = 4.dp,
                    onClick = { languageMenuExpanded = true },
                    modifier = Modifier.testTag("welcome_language_selector")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "🌐 ${state.selectedLanguage.nativeName}",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }

                DropdownMenu(
                    expanded = languageMenuExpanded,
                    onDismissRequest = { languageMenuExpanded = false },
                    modifier = Modifier
                        .widthIn(min = 220.dp, max = 300.dp)
                        .heightIn(max = 280.dp)
                ) {
                    AppLanguage.values().forEach { lang ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "${lang.nativeName} (${lang.englishName})",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            onClick = {
                                onSelectLanguage(lang)
                                languageMenuExpanded = false
                            }
                        )
                    }
                }
            }
        }

        // Bottom Editorial Glass Card: Headline, Supporting text & Get Started CTA (Explore First removed)
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 20.dp, vertical = 24.dp)
                .widthIn(max = 640.dp)
                .fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            LiquidGlassSurface(
                cornerRadius = 28.dp,
                strongFill = true,
                elevation = 12.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = "THE VEDIC CALENDAR & RITUAL COMPANION",
                        style = MaterialTheme.typography.labelSmall,
                        color = glassTokens.decorativeGold,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = strings.heroTagline,
                        style = MaterialTheme.typography.headlineMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = strings.heroSubtagline,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center
                    )

                    Spacer(modifier = Modifier.height(20.dp))

                    Button(
                        onClick = onGetStarted,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(54.dp)
                            .testTag("welcome_get_started_button"),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary)
                    ) {
                        Text(
                            text = "Get Started",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}
