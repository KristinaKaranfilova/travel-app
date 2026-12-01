package mk.diplomska.travel.evaluation;

import mk.diplomska.travel.city.City;
import mk.diplomska.travel.city.CityService;
import mk.diplomska.travel.itinerary.*;
import mk.diplomska.travel.place.*;
import mk.diplomska.travel.weather.DayWeather;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Евалуација на РЕЛЕВАНТНОСТА на препораките (за поглавјето „Евалуација“ во трудот).
 *
 * Дел A, избор на атракции: за секој град × профил на корисник, нашиот избор се споредува со
 * едноставни основни пристапи (baselines) и со верзии без еден дел од алгоритмот (ablation):
 *   - Наш пристап:         оценка (популарност + интереси) + ограничување за разновидност
 *   - Без интереси:        само популарност + разновидност (колку придонесува персонализацијата)
 *   - Без разновидност:    оценка, без ограничувањето по категорија
 *   - Најблиски:           најблиските до центарот на градот
 *   - Случаен избор:       просек од 50 случајни избори
 * Метрики: совпаѓање со интересите, популарност (има Wikipedia/Wikidata), разновидност, оддалеченост.
 *
 * Дел B, цел план (нашиот пристап) со контролирана временска прогноза (вториот ден е дождлив):
 *   - удел затворени места во дождливиот ден, со и без доделувањето според времето
 *   - изводливост: дали посетите се во работното време (каде OSM го наведува)
 *   - пешачење по ден, оброци (ручек/вечера) и колку е далеку рестораните
 */
@Component
public class RecommendationEvaluation {

    /** 5-те градови од дипломската + два града со автоматски внесен водич. */
    static final List<Long> CITY_IDS = List.of(1L, 2L, 3L, 4L, 5L, 8L, 13L);
    static final int RANDOM_RUNS = 50;
    /** Фиксен датум (понеделник), за работното време да се проверува секогаш исто. */
    static final LocalDate START = LocalDate.of(2026, 12, 7);

    record Profile(String name, Set<Interest> interests, Pace pace, int days) {
        boolean allInterests() {
            return interests.size() == Interest.values().length;
        }
    }

    static final List<Profile> PROFILES = List.of(
            new Profile("Култура + историја, нормално, 3 дена", EnumSet.of(Interest.CULTURE, Interest.HISTORY), Pace.NORMAL, 3),
            new Profile("Природа, опуштено, 3 дена", EnumSet.of(Interest.NATURE), Pace.RELAXED, 3),
            new Profile("Религија, интензивно, 2 дена", EnumSet.of(Interest.RELIGION), Pace.INTENSIVE, 2),
            new Profile("Сите интереси, интензивно, 3 дена", EnumSet.allOf(Interest.class), Pace.INTENSIVE, 3));

    /** Метрики за еден избор на атракции. */
    record Selection(double interestMatch, double popular, double maxCategoryShare, double categories, double distanceKm) {
        static Selection average(List<Selection> list) {
            return new Selection(
                    list.stream().mapToDouble(Selection::interestMatch).average().orElse(0),
                    list.stream().mapToDouble(Selection::popular).average().orElse(0),
                    list.stream().mapToDouble(Selection::maxCategoryShare).average().orElse(0),
                    list.stream().mapToDouble(Selection::categories).average().orElse(0),
                    list.stream().mapToDouble(Selection::distanceKm).average().orElse(0));
        }
    }

    private final CityService cityService;
    private final PlaceService placeService;
    private final KMeansClusterer clusterer;
    private final WeatherAssigner weatherAssigner;
    private final RouteOptimizer routeOptimizer;
    private final ScheduleBuilder scheduleBuilder;

    public RecommendationEvaluation(CityService cityService, PlaceService placeService, KMeansClusterer clusterer,
                                    WeatherAssigner weatherAssigner, RouteOptimizer routeOptimizer,
                                    ScheduleBuilder scheduleBuilder) {
        this.cityService = cityService;
        this.placeService = placeService;
        this.clusterer = clusterer;
        this.weatherAssigner = weatherAssigner;
        this.routeOptimizer = routeOptimizer;
        this.scheduleBuilder = scheduleBuilder;
    }

    /** Ја враќа содржината на results/recommendations.md */
    public String run() {
        List<String> methods = List.of("Наш пристап", "Без интереси", "Без разновидност", "Најблиски", "Случаен избор");
        Map<String, List<Selection>> personalised = new LinkedHashMap<>(); // профили со избрани интереси
        Map<String, List<Selection>> all = new LinkedHashMap<>();          // сите профили
        methods.forEach(m -> {
            personalised.put(m, new ArrayList<>());
            all.put(m, new ArrayList<>());
        });

        StringBuilder perCity = new StringBuilder("""
                | Град | Профил | Атракции во базата | Совпаѓање со интереси | Популарни | Најголем удел една категорија | Категории |
                |---|---|---|---|---|---|---|
                """);
        StringBuilder planRows = new StringBuilder("""
                | Град | Профил | Затворени во дожд. ден (со / без прогноза) | Посети во работно време | Непознато раб. време | Пешачење/ден (просек / макс) | Ручек и вечера | Пешачење до оброк |
                |---|---|---|---|---|---|---|---|
                """);
        StringBuilder skipped = new StringBuilder();

        // Збирни бројачи за делот B
        double rainyWith = 0, rainyWithout = 0, overallIndoor = 0;
        int rainyCases = 0;
        int visits = 0, knownHours = 0, openVisits = 0;
        double walkSum = 0, walkMax = 0;
        int dayCount = 0, daysWithLunch = 0, daysWithDinner = 0;
        List<Integer> mealWalks = new ArrayList<>();

        for (Long cityId : CITY_IDS) {
            City city = cityService.getById(cityId);
            List<Place> places;
            try {
                places = placeService.getPlaces(cityId);
            } catch (RuntimeException e) {
                skipped.append("- ").append(city.getName()).append(": ").append(e.getMessage()).append('\n');
                continue;
            }
            List<Place> attractions = ofKind(places, PlaceKind.ATTRACTION);
            List<Place> restaurants = ofKind(places, PlaceKind.RESTAURANT);
            List<Place> cafes = ofKind(places, PlaceKind.CAFE);

            for (Profile profile : PROFILES) {
                int count = profile.days() * profile.pace().placesPerDay();
                if (attractions.size() < count) {
                    skipped.append("- ").append(city.getName()).append(" / ").append(profile.name())
                            .append(": само ").append(attractions.size()).append(" атракции\n");
                    continue;
                }

                // ---------- Дел A: избор ----------
                Map<String, Selection> results = new LinkedHashMap<>();
                List<Place> ours = ItineraryService.select(attractions, profile.interests(), count, city.getLat(), city.getLon());
                results.put("Наш пристап", measure(ours, profile, city));
                results.put("Без интереси", measure(
                        ItineraryService.select(attractions, Set.of(), count, city.getLat(), city.getLon()), profile, city));
                results.put("Без разновидност", measure(topByScore(attractions, profile.interests(), count, city), profile, city));
                results.put("Најблиски", measure(nearest(attractions, count, city), profile, city));
                Random random = new Random(42);
                List<Selection> randomRuns = new ArrayList<>();
                for (int run = 0; run < RANDOM_RUNS; run++) {
                    List<Place> shuffled = new ArrayList<>(attractions);
                    Collections.shuffle(shuffled, random);
                    randomRuns.add(measure(shuffled.subList(0, count), profile, city));
                }
                results.put("Случаен избор", Selection.average(randomRuns));

                results.forEach((method, sel) -> {
                    all.get(method).add(sel);
                    if (!profile.allInterests()) {
                        personalised.get(method).add(sel);
                    }
                });
                Selection o = results.get("Наш пристап");
                perCity.append(String.format(Locale.ROOT, "| %s | %s | %d | %s | %s | %s | %.0f |%n",
                        city.getName(), profile.name(), attractions.size(),
                        profile.allInterests() ? "(сите)" : pct(o.interestMatch()), pct(o.popular()),
                        pct(o.maxCategoryShare()), o.categories()));

                // ---------- Дел B: цел план со контролирана прогноза ----------
                List<LocalDate> dates = START.datesUntil(START.plusDays(profile.days())).toList();
                Map<LocalDate, DayWeather> weather = syntheticWeather(dates);
                List<List<Place>> clusters = clusterer.cluster(ours, dates.size());
                List<List<Place>> withForecast = weatherAssigner.assign(clusters, dates, weather);
                LocalDate rainyDay = dates.get(1);
                rainyWith += indoorShare(withForecast.get(1));
                rainyWithout += indoorShare(clusters.get(1)); // истиот редослед како k-means, без прогноза
                overallIndoor += indoorShare(ours);
                rainyCases++;

                Set<Place> usedFood = new HashSet<>();
                int cityVisits = 0, cityKnown = 0, cityOpen = 0, lunches = 0, dinners = 0;
                double cityWalk = 0, cityMax = 0;
                List<Integer> cityMealWalks = new ArrayList<>();
                for (int i = 0; i < dates.size(); i++) {
                    List<Place> route = routeOptimizer.optimize(withForecast.get(i), city.getLat(), city.getLon());
                    DayPlan day = scheduleBuilder.build(i + 1, dates.get(i), weather.get(dates.get(i)), route,
                            restaurants, cafes, usedFood);
                    cityWalk += day.walkingKm();
                    cityMax = Math.max(cityMax, day.walkingKm());
                    for (ScheduleItem item : day.items()) {
                        switch (item.type()) {
                            case VISIT -> {
                                cityVisits++;
                                Boolean open = OpeningHours.openDuring(item.openingHours(),
                                        day.date().getDayOfWeek(), item.start(), item.end());
                                if (open != null) {
                                    cityKnown++;
                                    if (open) {
                                        cityOpen++;
                                    }
                                }
                            }
                            case LUNCH -> {
                                lunches++;
                                cityMealWalks.add(item.walkMinutes());
                            }
                            case DINNER -> {
                                dinners++;
                                cityMealWalks.add(item.walkMinutes());
                            }
                            default -> {
                            }
                        }
                    }
                }
                visits += cityVisits;
                knownHours += cityKnown;
                openVisits += cityOpen;
                walkSum += cityWalk;
                walkMax = Math.max(walkMax, cityMax);
                dayCount += dates.size();
                daysWithLunch += lunches;
                daysWithDinner += dinners;
                mealWalks.addAll(cityMealWalks);

                planRows.append(String.format(Locale.ROOT, "| %s | %s | %s / %s | %s | %s | %.1f / %.1f km | %d/%d и %d/%d | %.0f мин |%n",
                        city.getName(), profile.name(),
                        pct(indoorShare(withForecast.get(1))), pct(indoorShare(clusters.get(1))),
                        cityKnown == 0 ? "-" : pct(cityOpen / (double) cityKnown) + " (" + cityOpen + "/" + cityKnown + ")",
                        pct(1 - cityKnown / (double) Math.max(1, cityVisits)),
                        cityWalk / dates.size(), cityMax,
                        lunches, dates.size(), dinners, dates.size(),
                        cityMealWalks.stream().mapToInt(Integer::intValue).average().orElse(0)));
            }
        }

        // ---------- Збирни табели ----------
        StringBuilder summary = new StringBuilder("""
                | Пристап | Совпаѓање со интереси* | Популарни (Wikipedia/Wikidata) | Најголем удел една категорија | Број категории | Оддалеченост од центар |
                |---|---|---|---|---|---|
                """);
        for (String method : methods) {
            Selection p = Selection.average(personalised.get(method));
            Selection a = Selection.average(all.get(method));
            summary.append(String.format(Locale.ROOT, "| %s | %s | %s | %s | %.1f | %.2f km |%n",
                    method, pct(p.interestMatch()), pct(a.popular()), pct(a.maxCategoryShare()), a.categories(), a.distanceKm()));
        }

        int combos = all.get("Наш пристап").size();
        String weatherSummary = String.format(Locale.ROOT, """
                | Мерка | Вредност |
                |---|---|
                | Удел затворени места во дождливиот ден, СО доделување според прогнозата | %s |
                | Удел затворени места во дождливиот ден, БЕЗ доделување (редослед од k-means) | %s |
                | Удел затворени места во целото патување (за споредба) | %s |
                """, pct(rainyWith / rainyCases), pct(rainyWithout / rainyCases), pct(overallIndoor / rainyCases));
        String feasibility = String.format(Locale.ROOT, """
                | Мерка | Вредност |
                |---|---|
                | Посети вкупно | %d |
                | Посети со наведено (и протолкувано) работно време | %d (%s) |
                | Од нив, целата посета е во работното време | %d (%s) |
                | Просечно пешачење по ден / најдолг ден | %.1f km / %.1f km |
                | Денови со ручек / со вечера | %s / %s |
                | Просечно пешачење до ресторан за ручек или вечера | %.1f мин |
                """, visits, knownHours, pct(knownHours / (double) visits), openVisits,
                pct(openVisits / (double) Math.max(1, knownHours)), walkSum / dayCount, walkMax,
                pct(daysWithLunch / (double) dayCount), pct(daysWithDinner / (double) dayCount),
                mealWalks.stream().mapToInt(Integer::intValue).average().orElse(0));

        return """
                # Евалуација на релевантноста на препораките

                Градови: %s. Профили на корисници: %d. Вкупно %d комбинации (град × профил).
                Датум на почеток: %s (понеделник). За делот со времето, вториот ден е дождлив (80%% врнежи),
                а другите суви (10%%), за ефектот да се мери под исти услови во секој град.

                ## A. Избор на атракции: споредба со основни пристапи

                %s
                \\* Совпаѓањето со интереси е просек само за профилите со избрани интереси (кај „сите интереси“ е секогаш 100%%).
                „Популарни“ = местото има Wikipedia/Wikidata запис (мерка за познатост; OpenStreetMap нема оценки).
                Случајниот избор е просек од %d обиди.

                ### Нашиот пристап по град и профил

                %s
                ## B. Цел план: временска прогноза, изводливост, оброци

                ### Ефект на временската прогноза

                %s
                ### Изводливост и оброци

                %s
                ### По град и профил

                %s
                %s""".formatted(
                CITY_IDS.stream().map(id -> cityService.getById(id).getName()).collect(Collectors.joining(", ")),
                PROFILES.size(), combos, START, summary, RANDOM_RUNS, perCity,
                weatherSummary, feasibility, planRows,
                skipped.isEmpty() ? "" : "\n## Прескокнато\n\n" + skipped);
    }

    // ---------- Метрики ----------

    private static Selection measure(List<Place> selected, Profile profile, City city) {
        Map<PlaceCategory, Long> perCategory = selected.stream()
                .collect(Collectors.groupingBy(Place::getCategory, Collectors.counting()));
        double n = selected.size();
        return new Selection(
                selected.stream().filter(p -> profile.interests().contains(p.getCategory().interest())).count() / n,
                selected.stream().filter(Place::isHasWikipedia).count() / n,
                perCategory.values().stream().mapToLong(Long::longValue).max().orElse(0) / n,
                perCategory.size(),
                selected.stream().mapToDouble(p -> GeoUtils.distanceKm(p.getLat(), p.getLon(), city.getLat(), city.getLon()))
                        .average().orElse(0));
    }

    private static double indoorShare(List<Place> places) {
        return places.isEmpty() ? 0 : places.stream().filter(Place::isIndoor).count() / (double) places.size();
    }

    // ---------- Основни пристапи ----------

    /** Како нашиот пристап, но без ограничувањето за разновидност. */
    private static List<Place> topByScore(List<Place> attractions, Set<Interest> interests, int count, City city) {
        return attractions.stream()
                .sorted(Comparator.comparingInt((Place p) -> ItineraryService.score(p, interests)).reversed()
                        .thenComparingDouble(distance(city)))
                .limit(count).toList();
    }

    private static List<Place> nearest(List<Place> attractions, int count, City city) {
        return attractions.stream().sorted(Comparator.comparingDouble(distance(city))).limit(count).toList();
    }

    private static java.util.function.ToDoubleFunction<Place> distance(City city) {
        return p -> GeoUtils.distanceKm(p.getLat(), p.getLon(), city.getLat(), city.getLon());
    }

    private static Map<LocalDate, DayWeather> syntheticWeather(List<LocalDate> dates) {
        Map<LocalDate, DayWeather> weather = new HashMap<>();
        for (int i = 0; i < dates.size(); i++) {
            boolean rainy = i == 1;
            weather.put(dates.get(i), new DayWeather(dates.get(i), rainy ? 63 : 1, 14.0, 6.0, rainy ? 80 : 10));
        }
        return weather;
    }

    private static List<Place> ofKind(List<Place> places, PlaceKind kind) {
        return places.stream().filter(p -> p.getKind() == kind).toList();
    }

    private static String pct(double value) {
        return String.format(Locale.ROOT, "%.0f%%", value * 100);
    }
}
