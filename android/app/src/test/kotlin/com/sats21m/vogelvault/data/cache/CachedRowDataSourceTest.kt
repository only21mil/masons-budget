package com.sats21m.vogelvault.data.cache

import android.app.Application
import androidx.room.Room
import com.sats21m.vogelvault.data.BtcBillPayRow
import com.sats21m.vogelvault.data.BtcBalanceDocumentRow
import com.sats21m.vogelvault.data.BtcBalanceAccountRow
import com.sats21m.vogelvault.data.BtcBalanceTotalsRow
import com.sats21m.vogelvault.data.BtcSnapshotMetadataRow
import com.sats21m.vogelvault.data.BudgetCategoryRow
import com.sats21m.vogelvault.data.BudgetIncomeRow
import com.sats21m.vogelvault.data.BudgetDocumentSnapshot
import com.sats21m.vogelvault.data.BudgetQueryScope
import com.sats21m.vogelvault.data.ConvexConfig
import com.sats21m.vogelvault.data.ConvexFailure
import com.sats21m.vogelvault.data.ConvexResult
import com.sats21m.vogelvault.data.HttpTextResponse
import com.sats21m.vogelvault.data.MutableConvexConfigSource
import com.sats21m.vogelvault.data.RecordingPoster
import com.sats21m.vogelvault.data.IncomeRow
import com.sats21m.vogelvault.data.RowQueryRepository
import com.sats21m.vogelvault.data.RowQueryRepositories
import com.sats21m.vogelvault.data.RowReadModelLoader
import com.sats21m.vogelvault.data.latestBuy
import com.sats21m.vogelvault.data.RowSnapshot
import com.sats21m.vogelvault.data.RowVisibilityScope
import com.sats21m.vogelvault.data.RowReadFailure
import com.sats21m.vogelvault.data.rowReadFailures
import com.sats21m.vogelvault.domain.BtcAccount
import com.sats21m.vogelvault.domain.BtcBuy
import com.sats21m.vogelvault.domain.BtcTransfer
import com.sats21m.vogelvault.domain.BillPayBudgetEffect
import com.sats21m.vogelvault.domain.Custody
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.FiatValuation
import com.sats21m.vogelvault.domain.Freshness
import com.sats21m.vogelvault.domain.incomeAmount
import com.sats21m.vogelvault.domain.isSpend
import com.sats21m.vogelvault.domain.TodoItem
import com.sats21m.vogelvault.domain.Transaction
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CachedRowDataSourceTest {
    private lateinit var database: VaultDatabase
    private lateinit var dao: VaultCacheDao

    @BeforeTest
    fun setUp() {
        val context: Application = RuntimeEnvironment.getApplication()
        database =
            Room
                .inMemoryDatabaseBuilder(context, VaultDatabase::class.java)
                .allowMainThreadQueries()
                .build()
        dao = database.cacheDao()
    }

    @AfterTest
    fun tearDown() {
        database.close()
    }

    @Test
    fun `live read populates Room and remains the current UI source`() =
        runBlocking {
            val remote =
                FakeRows().apply {
                    transactions =
                        ConvexResult.Ok(
                            RowSnapshot(
                                rows = listOf(transaction("authorized", Long.MIN_VALUE)),
                                complete = true,
                            ),
                        )
                }
            val source = CachedRowDataSource(remote, dao, clock = { 100L })
            val viewer = FamilyMember.VICTOR
            val key = CacheQueryKeys.transactions(viewer.key)

            val loaded = source.load(viewer)

            assertFalse(loaded.unauthorized)
            assertEquals(Freshness.LIVE, loaded.data.transactions.status)
            assertEquals(listOf("authorized"), loaded.data.transactions.value.map { it.id })
            assertEquals(Long.MIN_VALUE, loaded.data.transactions.value.single().amount)
            assertEquals(listOf("authorized"), dao.observeTransactions(key).first().map { it.transactionId })
            assertTrue(dao.observeActiveSnapshot(key).first() != null)
        }

    @Test
    fun `uncached source still loads live rows and reports the cache unavailable`() =
        runBlocking {
            val remote =
                FakeRows().apply {
                    transactions =
                        ConvexResult.Ok(
                            RowSnapshot(rows = listOf(transaction("live-only", 500L)), complete = true),
                        )
                }
            val source = CachedRowDataSource(remote, dao = null, clock = { 100L })

            val observed = source.observe(FamilyMember.VICTOR).first()
            val loaded = source.load(FamilyMember.VICTOR)

            assertFalse(source.cacheAvailable)
            assertFalse(observed.staleAuthorization)
            // Not LOADING: the UI settles on the live read instead of waiting forever.
            assertEquals(Freshness.EMPTY, observed.data.transactions.status)
            assertTrue(observed.data.transactions.source.endsWith("cache unavailable"))
            assertEquals(Freshness.LIVE, loaded.data.transactions.status)
            assertEquals(listOf("live-only"), loaded.data.transactions.value.map { it.id })
            // Nothing was persisted to the (healthy) test database either.
            assertTrue(dao.observeTransactions(CacheQueryKeys.transactions("victor")).first().isEmpty())
        }

    @Test
    fun `Bitcoin buy fee survives remote cache and cached domain mapping`() =
        runBlocking {
            val buy = BtcBuy(
                id = "fee-buy",
                date = "2026-08-25",
                source = "River",
                sats = 100_000L,
                priceUsdCents = 6_500_000L,
                usdCents = 6_500L,
                owner = FamilyMember.VICTOR,
                feeUsdCents = 25L,
            )
            val remote = FakeRows().apply {
                buys = ConvexResult.Ok(RowSnapshot(listOf(buy), true))
            }
            val source = CachedRowDataSource(remote, dao, clock = { 123L })

            source.load(FamilyMember.VICTOR)

            val key = CacheQueryKeys.btcBuys("victor", "visible")
            assertEquals(25L, dao.observeBtcBuys(key).first().single().feeUsdCents)
            val cached = source.observe(FamilyMember.VICTOR).first {
                it.data.btcBuys.value.singleOrNull()?.id == buy.id
            }
            assertEquals(25L, cached.data.btcBuys.value.single().feeUsdCents)
        }

    @Test
    fun `live and cached latest buy use the same natural id tie breaker`() =
        runBlocking {
            val remote = FakeRows()
            val source = CachedRowDataSource(remote, dao, clock = { 123L })
            val scenarios = listOf(
                listOf(
                    BtcBuy("buy-9", "2026-08-25", "River", 1L, 900L, 9L, owner = FamilyMember.VICTOR),
                    BtcBuy("buy-10", "2026-08-25", "River", 1L, 1_000L, 10L, owner = FamilyMember.VICTOR),
                ),
                listOf(
                    BtcBuy("buy-a", "2026-08-25", "River", 1L, 1_100L, 11L, owner = FamilyMember.VICTOR),
                    BtcBuy("buy-b", "2026-08-25", "River", 1L, 1_200L, 12L, owner = FamilyMember.VICTOR),
                ),
            )

            for (buys in scenarios) {
                remote.buys = ConvexResult.Ok(RowSnapshot(buys, true))
                val live = RowReadModelLoader(remote).load(FamilyMember.VICTOR)
                source.load(FamilyMember.VICTOR)
                remote.offline = true
                val cached = source.observe(FamilyMember.VICTOR).first {
                    it.data.btcPriceCents == live.btcPriceCents && it.data.btcPriceAsOf == live.btcPriceAsOf
                }.data
                remote.offline = false

                assertEquals(buys.last().id, latestBuy(buys)?.id)
                assertEquals(live.btcPriceCents, cached.btcPriceCents)
                assertEquals(live.btcPriceAsOf, cached.btcPriceAsOf)
                assertEquals(buys.last().priceUsdCents, live.btcPriceCents)
                assertEquals(buys.last().date, live.btcPriceAsOf)
            }
        }

    @Test
    fun `populated nine slice snapshot round trips through the payload codec`() =
        runBlocking {
            val viewer = FamilyMember.VICTOR
            val tx = transaction("roundtrip-tx", 4_200L, updatedAtMs = 11L)
            val todo = TodoItem(
                id = "roundtrip-todo", title = "Review", owner = viewer,
                project = "Ledger", area = "Home", updatedAtMs = 12L,
            )
            val buy = BtcBuy(
                id = "roundtrip-buy", date = "2026-06-20", source = "River",
                sats = 50_000L, priceUsdCents = 6_500_000L, usdCents = 3_250_000L,
                owner = viewer, updatedAtMs = 13L,
            )
            val incomeRow = IncomeRow(
                id = "roundtrip-income", owner = viewer, date = "2026-06-15", month = "2026-06",
                amountCents = 900_000L, source = "Payroll", loggedBy = "victor", note = "payday",
                archimedesRequestId = "request-1", updatedAtMs = 14L,
            )
            val billPay = BtcBillPayRow(
                id = "roundtrip-bill", owner = viewer, date = "2026-06-18", month = "2026-06",
                merchant = "Power", category = "Utilities", budgetEffect = BillPayBudgetEffect.BUDGET_CATEGORY,
                amountUsdCents = 12_500L, btcSpentSats = 20_000L, btcPriceCents = 6_250_000L,
                platform = "River", note = "June bill", feeUsdCents = 25L, reference = "ref-1",
                updatedAtMs = 15L,
            )
            val transfer = BtcTransfer(
                id = "roundtrip-transfer", owner = viewer, date = "2026-06-19",
                fromAccountKey = "cold", toAccountKey = "hot", sats = 10_000L, feeSats = 15L,
                note = "rebalance", updatedAtMs = 16L,
            )
            val valuation = FiatValuation(
                cents = 123_456L, priceCents = 6_500_000L,
                quotedAt = "2026-06-20T12:00:00Z", source = "fixture", confidence = "verified",
            )
            val balance = BtcBalanceDocumentRow(
                owner = viewer, schemaVersion = 2L, asOf = "2026-06-20T12:00:00Z",
                accounts = listOf(BtcBalanceAccountRow("cold", "Cold", Custody.SELF_CUSTODY, 2_000_000L, 123_456L, valuation)),
                totals = BtcBalanceTotalsRow(2_000_000L, 123_456L, 0L, 2_000_000L, valuation),
                source = "fixture", basis = "spot", confidence = "verified", updatedAtMs = 17L,
            )
            val remote = FakeRows().apply {
                transactions = ConvexResult.Ok(RowSnapshot(listOf(tx), true))
                todos = ConvexResult.Ok(RowSnapshot(listOf(todo), true))
                buys = ConvexResult.Ok(RowSnapshot(listOf(buy), true))
                accounts = ConvexResult.Ok(RowSnapshot(listOf(BtcAccount("cold", "Cold", Custody.SELF_CUSTODY, 2_000_000L, 123_456L, viewer, valuation)), true))
                income = ConvexResult.Ok(RowSnapshot(listOf(incomeRow), true))
                billPays = ConvexResult.Ok(RowSnapshot(listOf(billPay), true))
                transfers = ConvexResult.Ok(RowSnapshot(listOf(transfer), true))
                budget = ConvexResult.Ok(BudgetDocumentSnapshot(
                    com.sats21m.vogelvault.data.BudgetDocumentRow(
                        owner = viewer, month = "June 2026", coinbaseOneBalanceCents = 0L,
                        categories = listOf(BudgetCategoryRow("Food", "fork", 100_000L)),
                        effectiveApr = "0.04", strategyNote = "steady", income = BudgetIncomeRow(
                            weeklyGrossCents = 1L, weeklyStrikeCents = 2L, weeklyRiverCents = 3L,
                            payFrequency = "weekly", monthlyGrossCents = 4L, mtdIncomeCents = 5L,
                            ytdIncomeCents = 6L, paychecks = emptyList(),
                        ), mtdIncomeCents = 5L, ytdIncomeCents = 6L, monthlyHistory = emptyList(), updatedAtMs = 18L,
                    ), true,
                ))
                balanceDocuments = ConvexResult.Ok(RowSnapshot(listOf(balance), true))
            }
            val source = CachedRowDataSource(remote, dao, clock = { 100L })

            source.load(viewer)
            remote.offline = true
            val cached = source.observe(viewer).first { it.data.budget.value?.month == "2026-06" }.data

            assertEquals(tx, cached.transactions.value.single())
            assertEquals(todo, cached.todos.value.single())
            assertEquals(buy, cached.btcBuys.value.single())
            assertEquals("2026-06", cached.budget.value?.month)
            assertEquals(100_000L, cached.budget.value?.categories?.single()?.budgetCents)
            assertEquals(5L, cached.budget.value?.income?.mtdIncomeCents)
            assertEquals(incomeRow.amountCents, cached.income.value.single().amountCents)
            assertEquals(BillPayBudgetEffect.BUDGET_CATEGORY, cached.btcBillPays.value.single().budgetEffect)
            assertEquals(transfer, cached.btcTransfers.value.single())
            assertEquals(valuation, cached.btcBalance.value?.fiatValuation)
            assertEquals(6_500_000L, cached.btcPriceCents)
            assertEquals("2026-06-20", cached.btcPriceAsOf)
            assertEquals(viewer, cached.btcBalanceReadOwner)
        }

    @Test
    fun `null budget and balance remain empty rather than error in Maddox fallback`() =
        runBlocking {
            val viewer = FamilyMember.MADDOX
            val remote = FakeRows()
            val source = CachedRowDataSource(remote, dao, clock = { 100L })

            source.load(viewer)
            remote.offline = true
            val loaded = source.load(viewer)
            val cached = source.observe(viewer).first { it.data.transactions.status == Freshness.STALE }.data

            assertEquals(Freshness.ERROR, loaded.data.transactions.status)
            assertTrue(listOf(
                cached.transactions, cached.budget, cached.income, cached.todos, cached.btcBuys,
                cached.btcAccounts, cached.btcBillPays, cached.btcTransfers, cached.btcBalance,
            ).none { it.status == Freshness.ERROR })
            assertEquals(Freshness.EMPTY, cached.budget.status)
            assertEquals(Freshness.EMPTY, cached.btcBalance.status)
        }

    @Test
    fun `latest generation follows monotonic id when the clock moves backward`() =
        runBlocking {
            val viewer = FamilyMember.VICTOR
            val remote = FakeRows().apply {
                transactions = ConvexResult.Ok(RowSnapshot(listOf(transaction("g1", 1L)), true))
            }
            var now = 1_000L
            val source = CachedRowDataSource(remote, dao, clock = { now })
            source.load(viewer)
            now = 500L
            remote.transactions = ConvexResult.Ok(RowSnapshot(listOf(transaction("g2", 2L)), true))
            source.load(viewer)

            val observed = source.observe(viewer).first {
                it.data.transactions.status == Freshness.STALE &&
                    it.data.transactions.value.singleOrNull()?.id == "g2"
            }
            assertEquals("g2", observed.data.transactions.value.single().id)
        }

    @Test
    fun `legacy income category survives encrypted cache round trip`() =
        runBlocking {
            val viewer = FamilyMember.VICTOR
            val remote = FakeRows().apply {
                transactions = ConvexResult.Ok(
                    RowSnapshot(listOf(transaction("income-cache", 4_200L, category = " Income ")), true),
                )
            }
            val source = CachedRowDataSource(remote, dao, clock = { 100L })
            source.load(viewer)
            remote.offline = true
            val row = source.observe(viewer).first {
                it.data.transactions.status == Freshness.STALE && it.data.transactions.value.isNotEmpty()
            }.data.transactions.value.single()
            assertEquals(0L, row.spendAmount)
            assertEquals(0L, row.displaySpendAmount)
            assertFalse(row.isSpend)
            assertEquals(4_200L, row.incomeAmount)
        }

    @Test
    fun `each failed projection leaves the previously committed generation whole`() =
        runBlocking {
            val viewer = FamilyMember.VICTOR
            val remote = FakeRows()
            val source = CachedRowDataSource(remote, dao, clock = { 100L })
            source.load(viewer)
            val baseline = source.observe(viewer).first { it.data.transactions.status == Freshness.STALE }
            val generationId = dao.observeLatestGeneration(viewer.key, 0L).first()?.id
            assertNotNull(generationId)

            val projections = listOf(
                "transactions", "budget", "income", "todos", "btcBuys", "btcAccounts",
                "btcBillPays", "btcTransfers", "btcBalance",
            )
            for (projection in projections) {
                remote.failedProjection = projection
                val loaded = source.load(viewer)
                assertEquals(
                    Freshness.ERROR,
                    listOf(
                        loaded.data.transactions, loaded.data.budget, loaded.data.income,
                        loaded.data.todos, loaded.data.btcBuys, loaded.data.btcAccounts,
                        loaded.data.btcBillPays, loaded.data.btcTransfers, loaded.data.btcBalance,
                    )[projections.indexOf(projection)].status,
                )
                assertEquals(generationId, dao.observeLatestGeneration(viewer.key, 0L).first()?.id)
                val visible = source.observe(viewer).first { it.data.transactions.status == Freshness.STALE }
                assertEquals(baseline.data.transactions.value, visible.data.transactions.value)
                assertEquals(baseline.data.todos.value, visible.data.todos.value)
                assertEquals(baseline.data.btcBuys.value, visible.data.btcBuys.value)
                assertEquals(baseline.data.btcAccounts.value, visible.data.btcAccounts.value)
                assertEquals(baseline.data.budget.value, visible.data.budget.value)
                assertEquals(baseline.data.income.value, visible.data.income.value)
                assertEquals(baseline.data.btcBillPays.value, visible.data.btcBillPays.value)
                assertEquals(baseline.data.btcTransfers.value, visible.data.btcTransfers.value)
                assertEquals(baseline.data.btcBalance.value, visible.data.btcBalance.value)
                remote.failedProjection = null
            }
        }

    @Test
    fun `buy cache rows stamp the server revision the way transaction rows do`() =
        runBlocking {
            val buy = BtcBuy(
                id = "revision-buy",
                date = "2026-08-25",
                source = "River",
                sats = 100_000L,
                priceUsdCents = 6_500_000L,
                usdCents = 6_500L,
                owner = FamilyMember.VICTOR,
                updatedAtMs = 1_777_777_777_777L,
            )
            val remote = FakeRows().apply {
                buys = ConvexResult.Ok(RowSnapshot(listOf(buy), true))
            }
            val source = CachedRowDataSource(remote, dao, clock = { 123L })

            source.load(FamilyMember.VICTOR)

            val key = CacheQueryKeys.btcBuys("victor", "visible")
            assertEquals(
                1_777_777_777_777L,
                dao.observeBtcBuys(key).first().single().updatedAtMs,
                "the cached buy must carry the row's server revision, not the fetch clock",
            )
        }

    @Test
    fun `todo cache preserves exact owner revision and mutation fields`() =
        runBlocking {
            val todo = TodoItem(
                id = "mason-task",
                title = "Finish report",
                done = true,
                project = "School",
                area = "Classes",
                due = "2026-08-25",
                flagged = true,
                owner = FamilyMember.MASON,
                lane = "sats",
                notes = "Keep this private",
                priority = 3L,
                createdAt = "2026-08-24T00:00:00.000Z",
                updatedAt = "2026-08-25T00:00:00.000Z",
                completedAt = "2026-08-25T00:00:00.000Z",
                updatedAtMs = 1_800_000_000_000L,
            )
            val remote = FakeRows().apply {
                todos = ConvexResult.Ok(RowSnapshot(listOf(todo), true))
            }
            val source = CachedRowDataSource(remote, dao, clock = { 1_900_000_000_000L })

            source.load(FamilyMember.MASON)

            val key = CacheQueryKeys.todos("mason")
            val entity = dao.observeTodos(key).first().single()
            assertEquals("todos", entity.sourceFile)
            assertEquals(todo.updatedAtMs, entity.updatedAtMs)
            assertEquals(todo.notes, entity.notes)
            val cached = source.observe(FamilyMember.MASON).first {
                it.data.todos.value.singleOrNull()?.id == todo.id
            }.data.todos.value.single()
            assertEquals(todo, cached)
        }

    @Test
    fun `Bitcoin posting fields and remote revision survive the Room cache`() =
        runBlocking {
            val revision = 1_777_777_777_777L
            val remote =
                FakeRows().apply {
                    transactions =
                        ConvexResult.Ok(
                            RowSnapshot(
                                rows = listOf(
                                    transaction(
                                        id = "btc-income",
                                        amount = 8_000L,
                                        category = "Income",
                                        amountSats = 123_456L,
                                        bitcoinAccountKey = "river-wallet",
                                        updatedAtMs = revision,
                                    ),
                                ),
                                complete = true,
                            ),
                        )
                }
            val source = CachedRowDataSource(remote, dao, clock = { 100L })
            val key = CacheQueryKeys.transactions(FamilyMember.VICTOR.key)

            val loaded = source.load(FamilyMember.VICTOR)
            val transaction = loaded.data.transactions.value.single()
            val cached = dao.observeTransactions(key).first().single()

            assertEquals(123_456L, transaction.amountSats)
            assertEquals("river-wallet", transaction.bitcoinAccountKey)
            assertEquals(revision, transaction.updatedAtMs)
            assertEquals(123_456L, cached.amountSats)
            assertEquals("river-wallet", cached.bitcoinAccountKey)
            assertEquals(revision, cached.updatedAtMs)
        }

    @Test
    fun `unauthorized read invalidates current observers and hides the cached snapshot`() =
        runBlocking {
            var now = 100L
            val remote = FakeRows()
            val manualConfig =
                ConvexConfig(
                    deploymentUrl = "https://example.convex.cloud",
                    readToken = "manual-test-token",
                    remoteReadEnabled = true,
                )
            val rejectionCount = AtomicInteger()
            val rejectedConfig = AtomicReference<ConvexConfig>()
            val source =
                CachedRowDataSource(
                    remote = remote,
                    dao = dao,
                    clock = { now },
                    configSource = MutableConvexConfigSource(manualConfig),
                    onUnauthorized = {
                        rejectionCount.incrementAndGet()
                        rejectedConfig.set(it)
                        false
                    },
                )
            val viewer = FamilyMember.VICTOR
            val key = CacheQueryKeys.transactions(viewer.key)
            remote.transactions = ConvexResult.Ok(RowSnapshot(listOf(transaction("old", 1L)), true))
            source.load(viewer)

            now = 200L
            remote.unauthorized = true
            val loaded = source.load(viewer)

            val rejected =
                source.observe(viewer).first {
                    it.staleAuthorization
                }
            assertTrue(loaded.unauthorized)
            assertEquals(Freshness.STALE, rejected.data.transactions.status)
            assertTrue(rejected.data.transactions.value.isEmpty())
            assertTrue(dao.observeTransactions(key).first().isEmpty())
            assertEquals(null, dao.observeActiveSnapshot(key).first())
            assertEquals(
                SnapshotAuthorization.UNAUTHORIZED,
                dao.snapshots(key).single().authorization,
            )
            assertEquals(1, rejectionCount.get())
            assertEquals(manualConfig, rejectedConfig.get())
        }

    @Test
    fun `usable replacement configuration is retried once after token rejection`() =
        runBlocking {
            val remote = FakeRows().apply { unauthorized = true }
            val manualConfig =
                ConvexConfig(
                    deploymentUrl = "https://example.convex.cloud",
                    readToken = "manual-test-token",
                    remoteReadEnabled = true,
                )
            val replacementConfig =
                ConvexConfig(
                    deploymentUrl = "https://example.convex.cloud",
                    readToken = "replacement-test-token",
                    remoteReadEnabled = true,
                )
            val configSource = MutableConvexConfigSource(manualConfig)
            val rejectionCount = AtomicInteger()
            val source =
                CachedRowDataSource(
                    remote = remote,
                    dao = dao,
                    configSource = configSource,
                    onUnauthorized = {
                        rejectionCount.incrementAndGet()
                        configSource.update(replacementConfig)
                        remote.unauthorized = false
                        true
                    },
                )

            val loaded = source.load(FamilyMember.VICTOR)

            assertFalse(loaded.unauthorized)
            assertEquals(1, rejectionCount.get())
            assertEquals(replacementConfig, configSource.current())
        }

    @Test
    fun `read token fallback survives a cache authorization marker failure`() =
        runBlocking {
            val remote = FakeRows().apply {
                failReadTokenInvalidOnce = true
            }
            val rejectedConfig =
                ConvexConfig(
                    deploymentUrl = "https://example.convex.cloud",
                    readToken = "rejected-test-token",
                    remoteReadEnabled = true,
                )
            val replacementConfig =
                ConvexConfig(
                    deploymentUrl = "https://example.convex.cloud",
                    readToken = "replacement-test-token",
                    remoteReadEnabled = true,
                )
            val configSource = MutableConvexConfigSource(rejectedConfig)
            var fallbackCalls = 0
            val source = CachedRowDataSource(
                remote = remote,
                dao = ThrowingAuthorizationMarkerDao(),
                configSource = configSource,
                onReadTokenInvalid = {
                    fallbackCalls += 1
                    configSource.update(replacementConfig)
                    true
                },
            )

            val loaded = source.load(FamilyMember.VICTOR)

            assertEquals(1, fallbackCalls)
            assertFalse(loaded.unauthorized)
            assertEquals(Freshness.LIVE, loaded.data.transactions.status)
        }

    @Test
    fun `unauthorized read remains unauthorized when cache marker fails`() =
        runBlocking {
            val remote = FakeRows().apply { unauthorized = true }
            val source = CachedRowDataSource(
                remote = remote,
                dao = ThrowingAuthorizationMarkerDao(),
                onUnauthorized = { false },
            )

            val loaded = source.load(FamilyMember.VICTOR)

            assertTrue(loaded.unauthorized)
            assertTrue(RowReadFailure.UNAUTHORIZED in loaded.data.rowReadFailures)
            assertFalse(RowReadFailure.MALFORMED_PAYLOAD in loaded.data.rowReadFailures)
        }

    @Test
    fun `replacement installed by concurrent finance read still retries rows`() =
        runBlocking {
            val remote = FakeRows().apply { unauthorized = true }
            val rejected =
                ConvexConfig(
                    deploymentUrl = "https://example.convex.cloud",
                    readToken = "manual-test-token",
                    remoteReadEnabled = true,
                )
            val replacementConfig =
                ConvexConfig(
                    deploymentUrl = "https://example.convex.cloud",
                    readToken = "replacement-test-token",
                    remoteReadEnabled = true,
                )
            val configSource = MutableConvexConfigSource(rejected)
            val source =
                CachedRowDataSource(
                    remote = remote,
                    dao = dao,
                    configSource = configSource,
                    onUnauthorized = {
                        // Mirrors finance winning the shared compare-and-clear lock.
                        configSource.update(replacementConfig)
                        remote.unauthorized = false
                        false
                    },
                )

            val loaded = source.load(FamilyMember.VICTOR)

            assertFalse(loaded.unauthorized)
            assertEquals(Freshness.LIVE, loaded.data.transactions.status)
            assertEquals(replacementConfig, configSource.current())
        }

    @Test
    fun `bare http 401 is a non-destructive http failure`() =
        runBlocking {
            val rejectionCount = AtomicInteger()
            val config =
                ConvexConfig(
                    deploymentUrl = "https://example.convex.cloud",
                    readToken = "manual-test-token",
                    remoteReadEnabled = true,
                )
            val configSource = MutableConvexConfigSource(config)
            // A bare HTTP 401 does not identify a rejected device credential.
            val remote =
                RowQueryRepositories.convex(
                    configSource = configSource,
                    http = RecordingPoster(HttpTextResponse(401, "")),
                )
            val source =
                CachedRowDataSource(
                    remote = remote,
                    dao = dao,
                    configSource = configSource,
                    onUnauthorized = {
                        rejectionCount.incrementAndGet()
                        false
                    },
                )

            val loaded = source.load(FamilyMember.VICTOR)

            assertFalse(loaded.unauthorized)
            assertEquals(0, rejectionCount.get())
        }

    @Test
    fun `offline read serves the authorized Room snapshot clearly marked stale`() =
        runBlocking {
            val remote = FakeRows()
            val source = CachedRowDataSource(remote, dao, clock = { 100L })
            val viewer = FamilyMember.VICTOR
            remote.transactions = ConvexResult.Ok(RowSnapshot(listOf(transaction("cached", 42L)), true))
            source.load(viewer)

            remote.offline = true
            val loaded = source.load(viewer)
            val cached =
                source.observe(viewer).first {
                    it.data.transactions.value.singleOrNull()?.id == "cached"
                }

            assertEquals(Freshness.ERROR, loaded.data.transactions.status)
            assertFalse(loaded.unauthorized)
            assertFalse(cached.staleAuthorization)
            assertEquals(Freshness.STALE, cached.data.transactions.status)
            assertTrue(cached.data.transactions.source.contains("cached"))
        }

    @Test
    fun `offline BTC cache preserves unavailable and explicit zero valuation`() =
        runBlocking {
            val viewer = FamilyMember.VICTOR
            val remote =
                FakeRows().apply {
                    accounts =
                        ConvexResult.Ok(
                            RowSnapshot(
                                listOf(
                                    BtcAccount(
                                        "cold",
                                        "Cold",
                                        Custody.SELF_CUSTODY,
                                        541_782_856L,
                                        0L,
                                        viewer,
                                    ),
                                    BtcAccount(
                                        "tiny",
                                        "Tiny",
                                        Custody.SELF_CUSTODY,
                                        1L,
                                        0L,
                                        viewer,
                                        FiatValuation(
                                            cents = 0L,
                                            priceCents = 6_000_000L,
                                            quotedAt = "2026-07-29T12:00:00Z",
                                            source = "fixture quote",
                                            confidence = "verified",
                                        ),
                                    ),
                                ),
                                true,
                            ),
                        )
                }
            val source = CachedRowDataSource(remote, dao, clock = { 100L })
            source.load(viewer)
            remote.offline = true

            val cached =
                source.observe(viewer).first {
                    it.data.btcAccounts.value.size == 2
                }.data.btcAccounts.value.associateBy { it.key }

            assertNull(cached.getValue("cold").fiatValuation)
            val tiny = assertNotNull(cached.getValue("tiny").fiatValuation)
            assertEquals(0L, tiny.cents)
            assertEquals("fixture quote", tiny.source)
            assertEquals("verified", tiny.confidence)
        }

    @Test
    fun `current disk cache preserves projected spend sign after reopen`() =
        runBlocking {
            val context: Application = RuntimeEnvironment.getApplication()
            val databaseName = "spend-sign-upgrade-test.db"
            context.deleteDatabase(databaseName)
            val remote =
                FakeRows().apply {
                    transactions =
                        ConvexResult.Ok(
                            RowSnapshot(
                                rows =
                                    listOf(
                                        transaction("old-convention", 3_750L).copy(
                                            spendAmount = -3_750L,
                                        ),
                                    ),
                                complete = true,
                            ),
                        )
                }

            val oldDatabase =
                Room
                    .databaseBuilder(context, VaultDatabase::class.java, databaseName)
                    .build()
            try {
                CachedRowDataSource(remote, oldDatabase.cacheDao(), clock = { 100L })
                    .load(FamilyMember.VICTOR)

                val columns =
                    oldDatabase.openHelper.readableDatabase
                        .query("PRAGMA table_info(`cached_transactions`)")
                        .use { cursor ->
                            buildSet {
                                val nameIndex = cursor.getColumnIndexOrThrow("name")
                                while (cursor.moveToNext()) {
                                    add(cursor.getString(nameIndex))
                                }
                            }
                        }
                assertEquals(7, oldDatabase.openHelper.readableDatabase.version)
                assertTrue("amount_cents" in columns)
                assertTrue("amount_sats" in columns)
                assertTrue("spend_amount" in columns)
                assertTrue("display_spend_amount" in columns)
                assertTrue("has_opposite_spend_sign" in columns)
            } finally {
                oldDatabase.close()
            }

            val reopenedDatabase =
                Room
                    .databaseBuilder(context, VaultDatabase::class.java, databaseName)
                    .build()
            try {
                val cached =
                    CachedRowDataSource(remote, reopenedDatabase.cacheDao())
                        .observe(FamilyMember.VICTOR)
                        .first {
                            it.data.transactions.value.singleOrNull()?.id == "old-convention"
                        }
                val transaction = cached.data.transactions.value.single()

                assertEquals(7, reopenedDatabase.openHelper.readableDatabase.version)
                assertEquals(3_750L, transaction.amount)
                assertEquals(-3_750L, transaction.spendAmount)
                assertEquals(3_750L, transaction.displaySpendAmount)
                assertTrue(transaction.hasOppositeSpendSign)
            } finally {
                reopenedDatabase.close()
                context.deleteDatabase(databaseName)
            }
        }

    @Test
    fun `later authorized read recovers from an unauthorized generation`() =
        runBlocking {
            var now = 100L
            val remote = FakeRows()
            val source = CachedRowDataSource(remote, dao, clock = { now })
            val viewer = FamilyMember.VICTOR
            val key = CacheQueryKeys.transactions(viewer.key)
            remote.transactions = ConvexResult.Ok(RowSnapshot(listOf(transaction("old", 1L)), true))
            source.load(viewer)
            remote.unauthorized = true
            source.load(viewer)

            now = 300L
            remote.unauthorized = false
            remote.transactions =
                ConvexResult.Ok(
                    RowSnapshot(
                        rows = listOf(transaction("recovered", Long.MAX_VALUE)),
                        complete = true,
                    ),
                )
            val loaded = source.load(viewer)

            val recovered =
                source.observe(viewer).first {
                    it.data.transactions.status == Freshness.STALE &&
                        it.data.transactions.value.singleOrNull()?.id == "recovered"
                }
            assertFalse(loaded.unauthorized)
            assertEquals(Freshness.LIVE, loaded.data.transactions.status)
            assertFalse(recovered.staleAuthorization)
            assertEquals(Long.MAX_VALUE, recovered.data.transactions.value.single().amount)
            assertEquals(listOf("recovered"), dao.observeTransactions(key).first().map { it.transactionId })
        }

    private fun transaction(
        id: String,
        amount: Long,
        category: String = "Home",
        amountSats: Long? = null,
        bitcoinAccountKey: String? = null,
        updatedAtMs: Long = 0L,
    ) = Transaction(
        id = id,
        date = "2026-07-27",
        merchant = "Test",
        amount = amount,
        category = category,
        owner = FamilyMember.VICTOR,
        amountSats = amountSats,
        bitcoinAccountKey = bitcoinAccountKey,
        updatedAtMs = updatedAtMs,
    )
}

private class FakeRows : RowQueryRepository {
    var unauthorized = false
    var offline = false
    var failedReason: String? = null
    var failedProjection: String? = null
    var failReadTokenInvalidOnce = false
    private val readTokenInvalidClaimed = AtomicBoolean(false)
    var transactions: ConvexResult<RowSnapshot<Transaction>> = ConvexResult.Ok(RowSnapshot(emptyList(), true))
    var todos: ConvexResult<RowSnapshot<TodoItem>> = ConvexResult.Ok(RowSnapshot(emptyList(), true))
    var buys: ConvexResult<RowSnapshot<BtcBuy>> = ConvexResult.Ok(RowSnapshot(emptyList(), true))
    var accounts: ConvexResult<RowSnapshot<BtcAccount>>? = null
    var income: ConvexResult<RowSnapshot<IncomeRow>> = ConvexResult.Ok(RowSnapshot(emptyList(), true))
    var transfers: ConvexResult<RowSnapshot<com.sats21m.vogelvault.domain.BtcTransfer>> = ConvexResult.Ok(RowSnapshot(emptyList(), true))
    var billPays: ConvexResult<RowSnapshot<BtcBillPayRow>> = ConvexResult.Ok(RowSnapshot(emptyList(), true))
    var budget: ConvexResult<BudgetDocumentSnapshot> = ConvexResult.Ok(BudgetDocumentSnapshot(null, true))
    var balanceDocuments: ConvexResult<RowSnapshot<BtcBalanceDocumentRow>> = ConvexResult.Ok(RowSnapshot(emptyList(), true))

    override suspend fun listTransactions(
        viewer: FamilyMember,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<Transaction>> {
        if (failReadTokenInvalidOnce && readTokenInvalidClaimed.compareAndSet(false, true)) {
            return ConvexResult.Failed(ConvexFailure.ReadTokenInvalid)
        }
        return when {
            failedProjection == "transactions" -> ConvexResult.Failed("transport failure")
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> transactions
        }
    }

    override suspend fun listTodos(
        viewer: FamilyMember,
        done: Boolean?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<TodoItem>> =
        when {
            failedProjection == "todos" -> ConvexResult.Failed("transport failure")
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> todos
        }

    override suspend fun listIncome(
        viewer: FamilyMember,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<IncomeRow>> =
        when {
            failedProjection == "income" -> ConvexResult.Failed("transport failure")
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> income
        }

    override suspend fun listBtcTransfers(
        viewer: FamilyMember, scope: RowVisibilityScope, month: String?, limit: Int?,
    ): ConvexResult<RowSnapshot<com.sats21m.vogelvault.domain.BtcTransfer>> =
        when {
            failedProjection == "btcTransfers" -> ConvexResult.Failed("transport failure")
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> transfers
        }

    override suspend fun listBtcBuys(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBuy>> =
        when {
            failedProjection == "btcBuys" -> ConvexResult.Failed("transport failure")
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> buys
        }

    override suspend fun listBtcBillPays(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        month: String?,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcBillPayRow>> =
        when {
            failedProjection == "btcBillPays" -> ConvexResult.Failed("transport failure")
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> billPays
        }

    override suspend fun listBtcAccounts(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
        limit: Int?,
    ): ConvexResult<RowSnapshot<BtcAccount>> =
        if (failedProjection == "btcAccounts") {
            ConvexResult.Failed("transport failure")
        } else if (unauthorized) {
            ConvexResult.Unauthorized
        } else if (failedReason != null) {
            ConvexResult.Failed(requireNotNull(failedReason))
        } else if (offline) {
            ConvexResult.Failed("transport failure")
        } else {
            accounts ?: ConvexResult.Ok(
                RowSnapshot(
                    listOf(BtcAccount("cold", "Cold", Custody.SELF_CUSTODY, 21L, 42L, viewer)),
                    true,
                ),
            )
        }

    override suspend fun getBudgetDocument(
        viewer: FamilyMember,
        scope: BudgetQueryScope,
    ): ConvexResult<BudgetDocumentSnapshot> =
        when {
            failedProjection == "budget" -> ConvexResult.Failed("transport failure")
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> budget
        }

    override suspend fun getBtcSnapshotMetadata(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcSnapshotMetadataRow>> =
        when {
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> ConvexResult.Disabled
        }

    override suspend fun listBtcBalanceDocuments(
        viewer: FamilyMember,
        scope: RowVisibilityScope,
    ): ConvexResult<RowSnapshot<BtcBalanceDocumentRow>> =
        when {
            failedProjection == "btcBalance" -> ConvexResult.Failed("transport failure")
            unauthorized -> ConvexResult.Unauthorized
            failedReason != null -> ConvexResult.Failed(requireNotNull(failedReason))
            offline -> ConvexResult.Failed("transport failure")
            else -> balanceDocuments
        }
}

private class ThrowingAuthorizationMarkerDao : VaultCacheDao() {
    override fun observeLatestGeneration(viewerKey: String, credentialEpoch: Long): Flow<CacheGeneration?> =
        flowOf(null)

    override suspend fun insertCacheGeneration(generation: CacheGeneration) = error("unused")
    override suspend fun nextCacheGeneration(): Long = error("unused")
    override suspend fun deleteOtherCredentialGenerations(viewerKey: String, credentialEpoch: Long): Int = error("unused")
    override suspend fun clearCachedTransactions() = error("unused")
    override suspend fun clearCachedTodos() = error("unused")
    override suspend fun clearCachedBtcBuys() = error("unused")
    override suspend fun clearCachedBtcAccounts() = error("unused")
    override suspend fun clearCachedBudgets() = error("unused")
    override suspend fun clearCachedIncome() = error("unused")
    override suspend fun clearCachedBtcBillPays() = error("unused")
    override suspend fun clearCachedBtcTransfers() = error("unused")
    override suspend fun clearCachedBtcBalances() = error("unused")
    override suspend fun clearQuerySnapshots() = error("unused")
    override suspend fun clearCacheGenerations() = error("unused")
    override fun observeTransactions(queryKey: String): Flow<List<CachedTransactionEntity>> = flowOf(emptyList())
    override fun observeTodos(queryKey: String): Flow<List<CachedTodoEntity>> = flowOf(emptyList())
    override fun observeBtcBuys(queryKey: String): Flow<List<CachedBtcBuyEntity>> = flowOf(emptyList())
    override fun observeBtcAccounts(queryKey: String): Flow<List<CachedBtcAccountEntity>> = flowOf(emptyList())
    override fun observeBudget(queryKey: String): Flow<CachedBudgetEntity?> = flowOf(null)
    override fun observeIncome(queryKey: String): Flow<List<CachedIncomeEntity>> = flowOf(emptyList())
    override fun observeBtcBillPays(queryKey: String): Flow<List<CachedBtcBillPayEntity>> = flowOf(emptyList())
    override fun observeBtcTransfers(queryKey: String): Flow<List<CachedBtcTransferEntity>> = flowOf(emptyList())
    override fun observeBtcBalance(queryKey: String): Flow<CachedBtcBalanceEntity?> = flowOf(null)
    override fun observeActiveSnapshot(queryKey: String): Flow<QuerySnapshotEntity?> = flowOf(null)
    override fun observeSnapshotState(queryKey: String): Flow<QuerySnapshotEntity?> = flowOf(null)
    override suspend fun snapshots(queryKey: String): List<QuerySnapshotEntity> = error("unused")
    override suspend fun nextGeneration(queryKey: String): Long = error("unused")
    override suspend fun insertSnapshot(snapshot: QuerySnapshotEntity) = error("unused")
    override suspend fun insertTransactions(rows: List<CachedTransactionEntity>) = error("unused")
    override suspend fun insertTodos(rows: List<CachedTodoEntity>) = error("unused")
    override suspend fun insertBtcBuys(rows: List<CachedBtcBuyEntity>) = error("unused")
    override suspend fun insertBtcAccounts(rows: List<CachedBtcAccountEntity>) = error("unused")
    override suspend fun insertBudgets(rows: List<CachedBudgetEntity>) = error("unused")
    override suspend fun insertIncome(rows: List<CachedIncomeEntity>) = error("unused")
    override suspend fun insertBtcBillPays(rows: List<CachedBtcBillPayEntity>) = error("unused")
    override suspend fun insertBtcTransfers(rows: List<CachedBtcTransferEntity>) = error("unused")
    override suspend fun insertBtcBalances(rows: List<CachedBtcBalanceEntity>) = error("unused")
    override suspend fun countTransactions(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun countTodos(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun countBtcBuys(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun countBtcAccounts(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun countBudgets(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun countIncome(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun countBtcBillPays(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun countBtcTransfers(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun countBtcBalances(queryKey: String, generation: Long): Long = error("unused")
    override suspend fun finishSnapshot(
        queryKey: String,
        generation: Long,
        finishedAtMs: Long,
        rowCount: Long,
        isComplete: Boolean,
        completeness: String,
    ) = error("unused")
    override suspend fun deactivateSnapshots(queryKey: String) = error("unused")
    override suspend fun activateSnapshot(queryKey: String, generation: Long, activatedAtMs: Long): Int = error("unused")
    override suspend fun invalidateActiveSnapshotForAuthorization(queryKey: String, rejectedAtMs: Long): Int =
        error("unused")
    override suspend fun pruneOldSnapshots(queryKey: String) = error("unused")

    override suspend fun markUnauthorized(queryKey: String, rejectedAtMs: Long): Int =
        error("SQLCipher marker failure")
}
