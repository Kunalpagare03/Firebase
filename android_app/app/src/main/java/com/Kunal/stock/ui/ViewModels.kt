package com.Kunal.stock.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.Kunal.stock.data.FirestoreRepository
import com.Kunal.stock.data.LiveQuote
import com.Kunal.stock.data.LocalPostgresSyncClient
import com.Kunal.stock.data.OptionSentimentData
import com.Kunal.stock.data.ScanStatus
import com.Kunal.stock.data.StockScanItem
import com.Kunal.stock.data.UiState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

class OptionSentimentViewModel(
    private val repository: FirestoreRepository = FirestoreRepository()
) : ViewModel() {

    private val _selectedSymbol = MutableStateFlow("NIFTY")
    val selectedSymbol: StateFlow<String> = _selectedSymbol.asStateFlow()

    private val _tradingCapital = MutableStateFlow(500_000.0)
    val tradingCapital: StateFlow<Double> = _tradingCapital.asStateFlow()

    private val _localLiveQuote = MutableStateFlow<LiveQuote?>(null)
    val localLiveQuote: StateFlow<LiveQuote?> = _localLiveQuote.asStateFlow()

    private val _localLinkStatus = MutableStateFlow("Searching for the PC quote service")
    val localLinkStatus: StateFlow<String> = _localLinkStatus.asStateFlow()

    private val _yahooFallbackSpot = MutableStateFlow(0.0 to 0L)
    val yahooFallbackSpot: StateFlow<Pair<Double, Long>> = _yahooFallbackSpot.asStateFlow()

    private var feedSyncJob: Job? = null
    private var syncedAppContext: Context? = null

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        if (syncedAppContext == null) {
            syncedAppContext = appCtx
            val prefs = appCtx.getSharedPreferences("kquant_capital_prefs", Context.MODE_PRIVATE)
            val savedCap = prefs.getFloat("trading_capital", 500_000f).toDouble()
            if (savedCap.isFinite() && savedCap >= 1_000.0) {
                _tradingCapital.value = savedCap
            }
            startLiveFeedSync(appCtx)
        }
    }

    fun updateCapital(context: Context, capital: Double) {
        if (!capital.isFinite() || capital <= 0.0) return
        _tradingCapital.value = capital
        context.applicationContext
            .getSharedPreferences("kquant_capital_prefs", Context.MODE_PRIVATE)
            .edit()
            .putFloat("trading_capital", capital.toFloat())
            .apply()
    }

    private fun startLiveFeedSync(appCtx: Context) {
        feedSyncJob?.cancel()
        feedSyncJob = viewModelScope.launch {
            launch {
                _selectedSymbol.collectLatest { sym ->
                    _localLiveQuote.value = null
                    _localLinkStatus.value = "Searching for the PC quote service"
                    while (isActive) {
                        try {
                            val q = LocalPostgresSyncClient.fetchLiveQuote(appCtx, sym)
                            _localLiveQuote.value = q
                            _localLinkStatus.value = if (q != null) "PC link active" else "PC reached; waiting for $sym"
                            delay(1000)
                        } catch (e: IOException) {
                            _localLinkStatus.value = e.localizedMessage?.takeIf { it.isNotBlank() }?.take(120)
                                ?: "Local PC quote link unavailable"
                            delay(10_000)
                        }
                    }
                }
            }
            launch {
                _selectedSymbol.collectLatest { sym ->
                    _yahooFallbackSpot.value = 0.0 to 0L
                    while (isActive) {
                        val price = LivePriceFetcher.fetchPrice(sym)
                        if (price != null && price.isFinite() && price > 0.0) {
                            _yahooFallbackSpot.value = price to System.currentTimeMillis()
                        }
                        delay(15_000)
                    }
                }
            }
        }
    }

    val scanStatus: StateFlow<ScanStatus> = repository.streamOptionStatus()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = ScanStatus()
        )

    @OptIn(ExperimentalCoroutinesApi::class)
    val liveQuote: StateFlow<LiveQuote?> = _selectedSymbol
        .flatMapLatest { symbol -> repository.streamLiveQuote(symbol) }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = null
        )

    private val _isTriggering = MutableStateFlow(false)
    val isTriggering: StateFlow<Boolean> = _isTriggering.asStateFlow()

    @OptIn(ExperimentalCoroutinesApi::class)
    val uiState: StateFlow<UiState<OptionSentimentData>> = _selectedSymbol
        .flatMapLatest { symbol ->
            repository.streamOptionSentiment(symbol)
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = UiState.Loading
        )

    fun setSymbol(symbol: String) {
        _selectedSymbol.value = symbol
    }

    fun triggerOptionRefresh(onComplete: (Boolean, String?) -> Unit = { _, _ -> }) {
        if (_isTriggering.value) return
        _isTriggering.value = true
        repository.triggerScan("option") { success, error ->
            _isTriggering.value = false
            onComplete(success, error)
        }
    }
}

class StockScanViewModel(
    private val repository: FirestoreRepository = FirestoreRepository()
) : ViewModel() {

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedFilter = MutableStateFlow("All")
    val selectedFilter: StateFlow<String> = _selectedFilter.asStateFlow()

    private val _selectedCategory = MutableStateFlow("ALL")
    val selectedCategory: StateFlow<String> = _selectedCategory.asStateFlow()

    val scanStatus: StateFlow<ScanStatus> = repository.streamScanStatus()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = ScanStatus()
        )

    private val _isTriggering = MutableStateFlow(false)
    val isTriggering: StateFlow<Boolean> = _isTriggering.asStateFlow()

    private val rawScansFlow: Flow<UiState<List<StockScanItem>>> = repository.streamStockScans()

    val filteredScans: StateFlow<UiState<List<StockScanItem>>> = combine(
        rawScansFlow,
        _searchQuery,
        _selectedFilter,
        _selectedCategory
    ) { state, query, filter, category ->
        when (state) {
            is UiState.Success -> {
                var list = state.data

                // Category filter (Intraday, Swing, Positional)
                if (category != "ALL") {
                    list = list.filter {
                        it.pattern.contains(category, ignoreCase = true) ||
                        it.recommendation.contains(category, ignoreCase = true)
                    }
                }

                // Query search
                if (query.isNotBlank()) {
                    list = list.filter {
                        it.symbol.contains(query, ignoreCase = true) ||
                        it.sector.contains(query, ignoreCase = true)
                    }
                }

                // Metric filters
                list = when (filter) {
                    "Score ≥ 4" -> list.filter { it.score >= 4 }
                    "Gainers" -> list.filter { it.changePct > 0 }
                    "Top R:R" -> list.sortedByDescending { it.riskReward }
                    else -> list
                }
                UiState.Success(list)
            }
            is UiState.Loading -> UiState.Loading
            is UiState.Error -> state
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = UiState.Loading
    )

    fun onSearchQueryChanged(query: String) {
        _searchQuery.value = query
    }

    fun onFilterSelected(filter: String) {
        _selectedFilter.value = filter
    }

    fun onCategorySelected(category: String) {
        _selectedCategory.value = category
    }

    fun triggerLiveScan(onComplete: (Boolean, String?) -> Unit = { _, _ -> }) {
        if (_isTriggering.value) return
        _isTriggering.value = true
        repository.triggerScan("stock") { success, error ->
            _isTriggering.value = false
            onComplete(success, error)
        }
    }
}
