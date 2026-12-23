package name.abuchen.portfolio.ui.api.crosscheck;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import name.abuchen.portfolio.model.Client;
import name.abuchen.portfolio.model.Transaction;
import name.abuchen.portfolio.util.Interval;

/**
 * A named reporting interval of the cross-check. Intervals are half-open
 * {@code (start, end]} like every PP interval: the start is the valuation day
 * before the first day of the period.
 */
public record CrossCheckPeriod(String code, Interval interval)
{
    /** 1D, YTD, 1Y, 3Y, since inception and the two previous calendar years */
    public static final List<String> DEFAULT_CODES = List.of("1D", "YTD", "1Y", "3Y", "SINCE_INCEPTION", "PAST_YEAR_1",
                    "PAST_YEAR_2");

    /** at most this many periods per request (each costs a few snapshots) */
    public static final int MAX_PERIODS = 12;

    public String label()
    {
        return code + " (" + interval.getStart() + ".." + interval.getEnd() + "]";
    }

    /**
     * Parses a comma-separated list of period codes. Besides the default codes
     * a custom range {@code YYYY-MM-DD_YYYY-MM-DD} (start exclusive, end
     * inclusive) is accepted.
     *
     * @throws IllegalArgumentException
     *             for an unknown code or too many periods
     */
    public static List<CrossCheckPeriod> parse(String codes, Client client, LocalDate today)
    {
        List<String> list = new ArrayList<>();
        if (codes == null || codes.isBlank())
            list.addAll(DEFAULT_CODES);
        else
            for (String c : codes.split(","))
                if (!c.isBlank())
                    list.add(c.trim().toUpperCase());

        if (list.size() > MAX_PERIODS)
            throw new IllegalArgumentException("At most " + MAX_PERIODS + " periods per request");

        List<CrossCheckPeriod> answer = new ArrayList<>();
        for (String code : list)
            answer.add(of(code, client, today));
        return answer;
    }

    public static CrossCheckPeriod of(String code, Client client, LocalDate today)
    {
        Interval interval = switch (code)
        {
            case "1D" -> Interval.of(today.minusDays(1), today);
            case "YTD" -> Interval.of(LocalDate.of(today.getYear() - 1, 12, 31), today);
            case "1Y" -> Interval.of(today.minusYears(1), today);
            case "3Y" -> Interval.of(today.minusYears(3), today);
            case "SINCE_INCEPTION" -> Interval.of(firstTransactionDate(client).orElse(today).minusDays(1), today);
            case "PAST_YEAR_1" -> Interval.of(LocalDate.of(today.getYear() - 2, 12, 31),
                            LocalDate.of(today.getYear() - 1, 12, 31));
            case "PAST_YEAR_2" -> Interval.of(LocalDate.of(today.getYear() - 3, 12, 31),
                            LocalDate.of(today.getYear() - 2, 12, 31));
            default -> custom(code);
        };
        return new CrossCheckPeriod(code, interval);
    }

    private static Interval custom(String code)
    {
        String[] parts = code.split("_");
        if (parts.length != 2)
            throw new IllegalArgumentException("Unknown period: " + code);
        try
        {
            LocalDate start = LocalDate.parse(parts[0]);
            LocalDate end = LocalDate.parse(parts[1]);
            if (!start.isBefore(end))
                throw new IllegalArgumentException("Period start must be before its end: " + code);
            return Interval.of(start, end);
        }
        catch (java.time.format.DateTimeParseException e)
        {
            throw new IllegalArgumentException("Unknown period: " + code, e);
        }
    }

    public static Optional<LocalDate> firstTransactionDate(Client client)
    {
        var portfolioDates = client.getPortfolios().stream().flatMap(p -> p.getTransactions().stream())
                        .map(Transaction::getDateTime);
        var accountDates = client.getAccounts().stream().flatMap(a -> a.getTransactions().stream())
                        .map(Transaction::getDateTime);
        return java.util.stream.Stream.concat(portfolioDates, accountDates).min(java.util.Comparator.naturalOrder())
                        .map(java.time.LocalDateTime::toLocalDate);
    }
}
