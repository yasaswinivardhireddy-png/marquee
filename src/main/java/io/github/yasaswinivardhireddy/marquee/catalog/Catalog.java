package io.github.yasaswinivardhireddy.marquee.catalog;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Plans and per-country prices. Reference data, loaded once and kept in memory. */
@Component
public class Catalog {

    public record Plan(String code, String name, int maxStreams, String quality, int rank) {
    }

    public record Price(String planCode, String country, String currency, long amountMinor) {
    }

    public record Offer(String plan, String name, int maxStreams, String quality, long priceMinor, String currency) {
    }

    private record Snapshot(Map<String, Plan> plans, Map<String, Price> prices) {
    }

    private final JdbcClient jdbc;
    private volatile Snapshot snapshot;

    public Catalog(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Plan> plan(String code) {
        return Optional.ofNullable(load().plans().get(code));
    }

    public Optional<Price> price(String plan, String country) {
        return Optional.ofNullable(load().prices().get(plan + "|" + country));
    }

    public List<Offer> offers(String country) {
        Snapshot s = load();
        return s.plans().values().stream()
                .sorted(Comparator.comparingInt(Plan::rank))
                .flatMap(p -> price(p.code(), country).stream()
                        .map(pr -> new Offer(p.code(), p.name(), p.maxStreams(), p.quality(), pr.amountMinor(), pr.currency())))
                .toList();
    }

    private Snapshot load() {
        Snapshot s = snapshot;
        if (s == null) {
            Map<String, Plan> plans = jdbc.sql("select code, name, max_streams, quality, rank from plans")
                    .query(Plan.class).list().stream().collect(Collectors.toMap(Plan::code, Function.identity()));
            Map<String, Price> prices = jdbc.sql("select plan_code, country, currency, amount_minor from plan_prices")
                    .query(Price.class).list().stream()
                    .collect(Collectors.toMap(p -> p.planCode() + "|" + p.country(), Function.identity()));
            s = new Snapshot(Map.copyOf(plans), Map.copyOf(prices));
            snapshot = s;
        }
        return s;
    }
}
