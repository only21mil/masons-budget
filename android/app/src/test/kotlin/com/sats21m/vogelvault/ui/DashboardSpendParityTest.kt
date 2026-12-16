package com.sats21m.vogelvault.ui

import com.sats21m.vogelvault.domain.BillPayBudgetEffect
import com.sats21m.vogelvault.domain.Budget
import com.sats21m.vogelvault.domain.BudgetCategory
import com.sats21m.vogelvault.domain.BtcBillPay
import com.sats21m.vogelvault.domain.FamilyMember
import com.sats21m.vogelvault.domain.Freshness
import com.sats21m.vogelvault.domain.Slice
import com.sats21m.vogelvault.domain.Transaction
import com.sats21m.vogelvault.domain.budgetBillPaysFor
import com.sats21m.vogelvault.domain.budgetTransactionsFor
import com.sats21m.vogelvault.domain.deriveBudgetSpend
import com.sats21m.vogelvault.domain.deriveMoneyOutToday
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Home "Spend" must be the same number the Budget screen and Money Out Today
 * derive. These rows are the Contract 3.5 golden fixture (synthetic), plus the
 * shapes that used to split Home from Budget.
 */
class DashboardSpendParityTest {
    private val month = "2027-01"

    private fun tx(id: String, owner: FamilyMember, date: String, category: String, cents: Long) =
        Transaction(
            id = id,
            date = date,
            merchant = id,
            amount = cents,
            category = category,
            owner = owner,
        )

    private fun billPay(
        id: String,
        owner: FamilyMember,
        date: String,
        category: String,
        effect: BillPayBudgetEffect?,
        amountCents: Long,
        feeCents: Long,
    ) = BtcBillPay(
        id = id,
        date = date,
        merchant = id,
        category = category,
        budgetEffect = effect,
        amountUsdCents = amountCents,
        btcSpentSats = 1L,
        feeUsdCents = feeCents,
        platform = null,
        note = null,
        owner = owner,
    )

    private val transactions = listOf(
        tx("t1", FamilyMember.VICTOR, "2027-01-03", "Groceries", 12_345),
        tx("t2", FamilyMember.VICTOR, "2027-01-03", "groceries", 1_000),
        tx("t3", FamilyMember.VICTOR, "2027-01-04", "Groceries", -2_000),
        tx("t4", FamilyMember.VICTOR, "2027-01-05", "Income", 500_000),
        tx("t5", FamilyMember.VICTOR, "2027-01-05", "income", 100),
        tx("t6", FamilyMember.VICTOR, "2027-01-06", "Credit Card Payment", 40_000),
        tx("t7", FamilyMember.RACHEL, "2027-01-07", "Hobbies", 3_000),
        tx("t8", FamilyMember.MASON, "2027-01-07", "Dining", 4_200),
        tx("t9", FamilyMember.VICTOR, "2026-12-31", "Dining", 9_999),
    )

    private val billPays = listOf(
        billPay("b1", FamilyMember.VICTOR, "2027-01-03", "Utilities", BillPayBudgetEffect.BUDGET_CATEGORY, 2_975, 25),
        billPay("b2", FamilyMember.VICTOR, "2027-01-06", "Credit Card Payment", BillPayBudgetEffect.CREDIT_CARD_PAYMENT, 50_000, 10),
        billPay("b3", FamilyMember.RACHEL, "2027-01-07", "dining", BillPayBudgetEffect.BUDGET_CATEGORY, 1_000, 0),
        // A legacy row with no budgetEffect is a credit-card payment and counts nothing.
        billPay("b4", FamilyMember.VICTOR, "2027-01-07", "Utilities", null, 800, 5),
    )

    private val adultBudget = Budget(
        month = month,
        categories = listOf(
            BudgetCategory("Groceries", 50_000, 0),
            BudgetCategory("Dining", 20_000, 0),
            BudgetCategory("Utilities", 15_000, 0),
        ),
        owner = FamilyMember.VICTOR,
    )
    private val masonBudget = Budget(
        month = month,
        categories = listOf(BudgetCategory("Dining", 10_000, 0)),
        owner = FamilyMember.MASON,
    )

    private fun budgetFor(profile: FamilyMember) =
        if (profile.isAdult) adultBudget else masonBudget

    private fun homeSpend(profile: FamilyMember, month: String = this.month): Long? =
        dashboardSpendCents(
            month,
            transactions.budgetTransactionsFor(profile),
            billPays.budgetBillPaysFor(profile),
        )

    @Test
    fun `Home spend equals the budget total for rachel victor and mason`() {
        val expected = mapOf(
            FamilyMember.RACHEL to 18_345L,
            FamilyMember.VICTOR to 18_345L,
            FamilyMember.MASON to 4_200L,
        )
        for ((profile, cents) in expected) {
            val budgetSpend = requireNotNull(
                deriveBudgetSpend(
                    budgetFor(profile),
                    transactions.budgetTransactionsFor(profile),
                    billPays.budgetBillPaysFor(profile),
                ),
            )
            assertEquals(cents, budgetSpend.totalSpend, "${profile.key} budget total")
            assertEquals(budgetSpend.totalSpend, homeSpend(profile), "${profile.key} Home spend")
        }
    }

    @Test
    fun `Home spend equals the sum of Money Out Today over the month`() {
        for (profile in listOf(FamilyMember.RACHEL, FamilyMember.VICTOR, FamilyMember.MASON)) {
            val scopedTransactions = transactions.budgetTransactionsFor(profile)
            val scopedBillPays = billPays.budgetBillPaysFor(profile)
            val days = (scopedTransactions.map { it.date } + scopedBillPays.map { it.date })
                .filter { it.startsWith(month) }
                .distinct()
            val moneyOut = days.sumOf { day ->
                deriveMoneyOutToday(profile, day, scopedTransactions, scopedBillPays).totalCents
            }
            assertEquals(moneyOut, homeSpend(profile), "${profile.key} month money out")
        }
    }

    @Test
    fun `the old transaction-only sum is not the Home spend`() {
        // Naive sum of spendAmount: counts "income" (100), the card payment (40,000)
        // and drops the budget_category bill pays, so it can never equal the budget.
        val naive = transactions.budgetTransactionsFor(FamilyMember.VICTOR)
            .filter { it.date.startsWith(month) }
            .sumOf { it.spendAmount }
        assertEquals(54_445L, naive)
        assertNotEquals(naive, homeSpend(FamilyMember.VICTOR))
    }

    @Test
    fun `padded lowercase income and credit card payment categories are excluded`() {
        val rows = listOf(
            tx("t1", FamilyMember.VICTOR, "2027-01-03", "Groceries", 12_345),
            tx("t2", FamilyMember.VICTOR, "2027-01-03", "groceries", 1_000),
            tx("t3", FamilyMember.VICTOR, "2027-01-04", "Groceries", -200),
            tx("income", FamilyMember.VICTOR, "2027-01-04", " income ", 30_000),
            tx("card", FamilyMember.VICTOR, "2027-01-04", " credit card payment ", 7_000),
        )
        val pays = listOf(
            billPay("bp1", FamilyMember.VICTOR, "2027-01-05", "Utilities", BillPayBudgetEffect.BUDGET_CATEGORY, 2_200, 25),
            billPay("bp2", FamilyMember.VICTOR, "2027-01-05", "Anything", BillPayBudgetEffect.CREDIT_CARD_PAYMENT, 4_000, 25),
        )
        val spend = dashboardSpendCents(month, rows, pays)
        assertEquals(15_370L, spend)
        assertEquals(
            requireNotNull(deriveBudgetSpend(adultBudget, rows, pays)).totalSpend,
            spend,
        )
    }

    @Test
    fun `transactions and bill pays outside the month are ignored`() {
        assertEquals(0L, homeSpend(FamilyMember.VICTOR, month = "2027-02"))
        assertEquals(9_999L, homeSpend(FamilyMember.VICTOR, month = "2026-12"))
    }

    @Test
    fun `an overflowing total withholds the figure like the budget does`() {
        val rows = listOf(
            tx("big1", FamilyMember.VICTOR, "2027-01-03", "Groceries", Long.MAX_VALUE),
            tx("big2", FamilyMember.VICTOR, "2027-01-04", "Dining", 1),
        )
        assertNull(dashboardSpendCents(month, rows, emptyList()))
        assertNull(deriveBudgetSpend(adultBudget, rows, emptyList()))
        val overflowingFee = listOf(
            billPay("big", FamilyMember.VICTOR, "2027-01-05", "Utilities", BillPayBudgetEffect.BUDGET_CATEGORY, Long.MAX_VALUE, 1),
        )
        assertNull(dashboardSpendCents(month, emptyList(), overflowingFee))
    }

    @Test
    fun `Home spend is unavailable when either the transactions or bill pays projection is`() {
        fun slice(status: Freshness) = Slice(status, emptyList<BtcBillPay>(), 1L, "test")

        val live = VaultUiState.of(FamilyMember.VICTOR, status = Freshness.LIVE)
        val whole = live.copy(
            data = live.data.copy(
                transactions = live.data.transactions.copy(status = Freshness.LIVE),
                btcBillPays = slice(Freshness.LIVE),
            ),
        )
        assertFalse(whole.homeSpendUnavailable())

        for (status in listOf(Freshness.ERROR, Freshness.LOADING, Freshness.EMPTY)) {
            val billPaysDown = whole.copy(data = whole.data.copy(btcBillPays = slice(status)))
            assertTrue(billPaysDown.homeSpendUnavailable(), "bill pays $status")

            val transactionsDown = whole.copy(
                data = whole.data.copy(transactions = whole.data.transactions.copy(status = status)),
            )
            assertTrue(transactionsDown.homeSpendUnavailable(), "transactions $status")
        }
        assertNotNull(homeSpend(FamilyMember.VICTOR))
    }
}
