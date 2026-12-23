package name.abuchen.portfolio.ui.api.data;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;

import java.util.EnumMap;
import java.util.Map;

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
    private static Map<CategoryType, Category> categories()
    {
        double[] values = { 1000, 10, 20, 30, 40, 5, 3, 7, 0, 1100 };
        String[] signs = { "", "+", "+", "+", "+", "-", "-", "+", "+", "" };
        Map<CategoryType, Category> list = new EnumMap<>(CategoryType.class);
        for (CategoryType type : CategoryType.values())
            list.put(type, new Category(type.name(), signs[type.ordinal()], eur(values[type.ordinal()])));
        return list;
    }

    @Test
    public void relevantTotalIncludesTheCurrencyGains()
    {
        var all = categories();
        Money total = PerformanceCalculationWidgetData.sumCategoryValuations(CurrencyUnit.EUR,
                        PerformanceCalculationWidgetData.byTypes(all::get, PerformanceCalculationWidgetData.RELEVANT));

        // 10 + 20 + 30 + 40 - 5 - 3 + 7. Before: positions 1..6 left out CURRENCY_GAINS: 92
        assertThat(total, is(eur(99)));
    }

    @Test
    public void reducedOtherMovementsDoNotContainTheRealizedGains()
    {
        var all = categories();
        Money other = PerformanceCalculationWidgetData.sumCategoryValuations(CurrencyUnit.EUR,
                        PerformanceCalculationWidgetData.byTypes(all::get, PerformanceCalculationWidgetData.REDUCED_OTHER));

        // 40 - 5 - 3 + 7. Before: positions 3..7 started at REALIZED_CAPITAL_GAINS: 69
        assertThat(other, is(eur(39)));
        assertThat(all.get(CategoryType.REALIZED_CAPITAL_GAINS).getValuation(),
                        is(eur(30)));
    }
}
