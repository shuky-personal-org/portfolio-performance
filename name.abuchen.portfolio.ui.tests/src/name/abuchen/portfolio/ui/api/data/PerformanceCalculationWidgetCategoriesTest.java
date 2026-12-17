package name.abuchen.portfolio.ui.api.data;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;

import name.abuchen.portfolio.money.CurrencyUnit;
import name.abuchen.portfolio.money.Money;
import name.abuchen.portfolio.money.Values;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot.Category;
import name.abuchen.portfolio.snapshot.ClientPerformanceSnapshot.CategoryType;

/**
 * INT-406, G-F1: the lines of the performance calculation are selected by
 * CategoryType, not by position (FOREX_CAPITAL_GAINS shifted the positions).
 */
@SuppressWarnings("nls")
public class PerformanceCalculationWidgetCategoriesTest
{
    private static Money eur(double amount)
    {
        return Money.of(CurrencyUnit.EUR, Values.Amount.factorize(amount));
    }

    /** One category per type in enum order, like ClientPerformanceSnapshot#getCategories. */
    private static List<Category> categories()
    {
        double[] values = { 1000, 10, 20, 30, 40, 5, 3, 7, 0, 1100 };
        String[] signs = { "", "+", "+", "+", "+", "-", "-", "+", "+", "" };
        List<Category> list = new ArrayList<>();
        for (CategoryType type : CategoryType.values())
            list.add(new Category(type.name(), signs[type.ordinal()], eur(values[type.ordinal()])));
        return list;
    }

    @Test
    public void relevantTotalIncludesTheCurrencyGains()
    {
        var all = categories();
        Money total = PerformanceCalculationWidgetData.sumCategoryValuations(CurrencyUnit.EUR,
                        PerformanceCalculationWidgetData.byTypes(all, PerformanceCalculationWidgetData.RELEVANT));

        // 10 + 20 + 30 + 40 - 5 - 3 + 7. Before: positions 1..6 left out CURRENCY_GAINS: 92
        assertThat(total, is(eur(99)));
    }

    @Test
    public void reducedOtherMovementsDoNotContainTheRealizedGains()
    {
        var all = categories();
        Money other = PerformanceCalculationWidgetData.sumCategoryValuations(CurrencyUnit.EUR,
                        PerformanceCalculationWidgetData.byTypes(all, PerformanceCalculationWidgetData.REDUCED_OTHER));

        // 40 - 5 - 3 + 7. Before: positions 3..7 started at REALIZED_CAPITAL_GAINS: 69
        assertThat(other, is(eur(39)));
        assertThat(PerformanceCalculationWidgetData.byType(all, CategoryType.REALIZED_CAPITAL_GAINS).getValuation(),
                        is(eur(30)));
    }
}
