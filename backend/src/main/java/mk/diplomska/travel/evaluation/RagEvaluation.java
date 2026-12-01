package mk.diplomska.travel.evaluation;

import mk.diplomska.travel.chat.ChatResponse;
import mk.diplomska.travel.chat.ChatService;
import mk.diplomska.travel.city.CityService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.document.Document;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Евалуација на RAG чет-ботот.
 *
 * Множество (resources/evaluation/rag_questions.csv): туристички прашања со очекуван дел од
 * Wikivoyage (на пр. „Каде да јадам?“ → Eat), за 5-те градови од трудот и за 2 града
 * чиј водич е внесен автоматски (Лисабон, Истанбул), и прашања надвор од темата (очекувано: одбиени).
 *
 * 1. Retrieval (автоматски):
 *    - Hit@5: дали барем едно од 5-те пронајдени парчиња е од очекуваниот дел
 *    - MRR: 1 / позиција на првото точно парче (1 = првото е точно, 0.5 = второто...)
 *    - сличност на најдоброто парче, за туристички и за прашања надвор од темата
 *    - влијание на прагот на сличност: колку туристички прашања добиваат одговор
 *      и колку прашања надвор од темата се одбиени, за различни прагови
 *
 * 2. Одговори (за оценка):
 *    за секое прашање се зачувуваат одговорот СО RAG и одговорот БЕЗ RAG
 *    (истиот модел, без контекст) во CSV, со празни колони за оценка, и времето на одговор.
 *    Дополнително rag_answers_review.md ги содржи и пронајдените делови од Wikivoyage,
 *    за оценувачот да провери дали одговорот е поткрепен од изворот.
 */
@Component
public class RagEvaluation {

    static final double[] THRESHOLDS = {0.3, 0.4, 0.5, 0.55, 0.6, 0.7};

    /** Пауза помеѓу повици до LLM-от, поради лимитот на бесплатниот план. */
    static final long PAUSE_BETWEEN_LLM_CALLS_MS = 5_000;

    private final ChatService chatService;
    private final ChatClient plainClient;
    private final CityService cityService;

    /** Резултат од генерирањето: CSV за табела и Markdown со изворите, за оценување. */
    public record Answers(String csv, String review) {
    }

    /** Колку знаци од секое пронајдено парче се прикажуваат во прегледот за оценување. */
    static final int REVIEW_CHUNK_CHARS = 900;

    public RagEvaluation(ChatService chatService, ChatClient.Builder builder, CityService cityService) {
        this.chatService = chatService;
        this.cityService = cityService;
        this.plainClient = builder
                .defaultSystem("Ти си туристички асистент. Одговори кратко (најмногу 5-6 реченици), "
                        + "на македонски, обичен текст без Markdown.")
                .build();
    }

    record Question(long cityId, String text, Set<String> expectedSections) {
        boolean offTopic() {
            return expectedSections.isEmpty();
        }
    }

    record RetrievalResult(Question question, List<String> sections, double topScore, int firstHitRank) {
    }

    public static List<Question> loadQuestions() {
        try {
            String csv = new ClassPathResource("evaluation/rag_questions.csv")
                    .getContentAsString(StandardCharsets.UTF_8);
            List<Question> questions = new ArrayList<>();
            for (String line : csv.lines().skip(1).toList()) { // прв ред е заглавие
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split(";");
                Set<String> expected = parts[2].equals("-") ? Set.of() : Set.of(parts[2].split("\\|"));
                questions.add(new Question(Long.parseLong(parts[0]), parts[1], expected));
            }
            return questions;
        } catch (IOException e) {
            throw new IllegalStateException("Не може да се прочита rag_questions.csv", e);
        }
    }

    /** Retrieval метрики. Враќа содржина за results/rag_retrieval.md */
    public String evaluateRetrieval() {
        List<RetrievalResult> results = new ArrayList<>();
        for (Question q : loadQuestions()) {
            // праг 0 = секогаш 5 резултати, за да ја видиме вистинската сличност
            List<Document> docs = chatService.retrieve(q.cityId(), q.text(), 0.0);
            List<String> sections = docs.stream().map(d -> String.valueOf(d.getMetadata().get("section"))).toList();
            double topScore = docs.isEmpty() || docs.get(0).getScore() == null ? 0 : docs.get(0).getScore();
            int firstHit = 0;
            for (int i = 0; i < sections.size(); i++) {
                if (q.expectedSections().contains(sections.get(i))) {
                    firstHit = i + 1;
                    break;
                }
            }
            results.add(new RetrievalResult(q, sections, topScore, firstHit));
        }

        List<RetrievalResult> tourism = results.stream().filter(r -> !r.question().offTopic()).toList();
        List<RetrievalResult> offTopic = results.stream().filter(r -> r.question().offTopic()).toList();

        double hitAt1 = tourism.stream().filter(r -> r.firstHitRank() == 1).count() / (double) tourism.size();
        double hitAt5 = tourism.stream().filter(r -> r.firstHitRank() > 0).count() / (double) tourism.size();
        double mrr = tourism.stream().mapToDouble(r -> r.firstHitRank() == 0 ? 0 : 1.0 / r.firstHitRank())
                .average().orElse(0);

        StringBuilder md = new StringBuilder();
        md.append("# Евалуација на RAG: пребарување (retrieval)\n\n");
        md.append(String.format(Locale.ROOT,
                "Прашања: %d туристички (7 градови) и %d надвор од темата. Top-K = 5.%n%n",
                tourism.size(), offTopic.size()));

        md.append("## Точност на пребарувањето (туристички прашања)\n\n");
        md.append("| Метрика | Вредност |\n|---|---|\n");
        md.append(String.format(Locale.ROOT, "| Hit@1 (првото парче е од точниот дел) | %.0f%% |%n", hitAt1 * 100));
        md.append(String.format(Locale.ROOT, "| Hit@5 (точниот дел е меѓу првите 5) | %.0f%% |%n", hitAt5 * 100));
        md.append(String.format(Locale.ROOT, "| MRR (Mean Reciprocal Rank) | %.2f |%n%n", mrr));

        md.append("## Сличност на најдоброто парче\n\n");
        md.append("| Вид прашања | Просек | Минимум | Максимум |\n|---|---|---|---|\n");
        md.append(scoreRow("Туристички", tourism));
        md.append(scoreRow("Надвор од темата", offTopic));

        md.append("\n## Избор на прагот на сличност\n\n");
        md.append("Ако најдоброто парче има сличност под прагот, ботот не одговара („немам информација“).\n\n");
        md.append("| Праг | Туристички прашања со одговор | Одбиени прашања надвор од темата |\n|---|---|---|\n");
        for (double t : THRESHOLDS) {
            long answered = tourism.stream().filter(r -> r.topScore() >= t).count();
            long rejected = offTopic.stream().filter(r -> r.topScore() < t).count();
            md.append(String.format(Locale.ROOT, "| %.2f | %d / %d | %d / %d |%n",
                    t, answered, tourism.size(), rejected, offTopic.size()));
        }

        md.append("\n## Детали по прашање\n\n");
        md.append("| Град | Прашање | Очекуван дел | Пронајдени делови (по ред) | Позиција | Сличност |\n");
        md.append("|---|---|---|---|---|---|\n");
        for (RetrievalResult r : results) {
            md.append(String.format(Locale.ROOT, "| %d | %s | %s | %s | %s | %.2f |%n",
                    r.question().cityId(), r.question().text(),
                    r.question().offTopic() ? "надвор од темата" : String.join(" / ", r.question().expectedSections()),
                    String.join(", ", r.sections()),
                    r.question().offTopic() ? "-" : (r.firstHitRank() == 0 ? "нема" : String.valueOf(r.firstHitRank())),
                    r.topScore()));
        }
        return md.toString();
    }

    private static String scoreRow(String label, List<RetrievalResult> results) {
        DoubleSummaryStatistics s = results.stream().mapToDouble(RetrievalResult::topScore).summaryStatistics();
        return String.format(Locale.ROOT, "| %s | %.2f | %.2f | %.2f |%n", label, s.getAverage(), s.getMin(), s.getMax());
    }

    /**
     * Одговори со RAG и без RAG, во CSV (раздвојувач ;) за оценка во Excel, плус преглед со изворите.
     * Колоните „оценка“ се празни: 2 = точно, 1 = делумно, 0 = погрешно/измислено.
     * Грешка кај едно прашање (на пр. Gemini е преоптоварен) не ја прекинува целата евалуација.
     */
    public Answers generateAnswers() {
        StringBuilder csv = new StringBuilder("﻿"); // BOM, за Excel да ја препознае кирилицата
        csv.append("id;cityId;град;прашање;очекуван дел;одговор СО RAG;извори;време СО RAG (s);оценка СО RAG;"
                + "одговор БЕЗ RAG;време БЕЗ RAG (s);оценка БЕЗ RAG\n");
        StringBuilder review = new StringBuilder("# Одговори за оценување (со изворите)\n\n");
        review.append("За секое прашање: одговорот СО RAG, пронајдените делови од Wikivoyage (првите ")
                .append(REVIEW_CHUNK_CHARS).append(" знаци од најмногу 3 парчиња) и одговорот БЕЗ RAG.\n\n");

        int id = 0;
        for (Question q : loadQuestions()) {
            id++;
            String city = cityName(q.cityId());

            long t0 = System.currentTimeMillis();
            String withRag;
            String sources;
            try {
                ChatResponse r = chatService.ask(q.cityId(), q.text());
                withRag = r.answer();
                sources = String.join(", ", r.sources().stream()
                        .map(s -> s.section() + " (" + s.score() + ")").toList());
            } catch (RuntimeException e) {
                withRag = "ГРЕШКА: " + e.getMessage();
                sources = "";
            }
            double ragSeconds = (System.currentTimeMillis() - t0) / 1000.0;
            sleep();

            long t1 = System.currentTimeMillis();
            String withoutRag;
            try {
                withoutRag = plainClient.prompt()
                        .user("Град: " + city + ". Прашање: " + q.text())
                        .call()
                        .content();
            } catch (RuntimeException e) {
                withoutRag = "ГРЕШКА: " + e.getMessage();
            }
            double plainSeconds = (System.currentTimeMillis() - t1) / 1000.0;
            sleep();

            String expected = q.offTopic() ? "надвор од темата" : String.join(" / ", q.expectedSections());
            csv.append(id).append(';').append(q.cityId()).append(';').append(cell(city)).append(';')
                    .append(cell(q.text())).append(';').append(cell(expected)).append(';')
                    .append(cell(withRag)).append(';').append(cell(sources)).append(';')
                    .append(String.format(Locale.ROOT, "%.1f", ragSeconds)).append(";;")
                    .append(cell(withoutRag)).append(';')
                    .append(String.format(Locale.ROOT, "%.1f", plainSeconds)).append(";\n");

            review.append("## ").append(id).append(". ").append(city).append(": ").append(q.text()).append("\n\n");
            review.append("Очекуван дел: ").append(expected).append("  \n");
            review.append("Извори: ").append(sources.isEmpty() ? "(нема, под прагот)" : sources).append("\n\n");
            review.append("**СО RAG** (").append(String.format(Locale.ROOT, "%.1f", ragSeconds)).append(" s):\n\n")
                    .append(quote(withRag)).append("\n\n");
            try {
                List<Document> docs = chatService.retrieve(q.cityId(), q.text(), 0.55);
                for (int i = 0; i < Math.min(3, docs.size()); i++) {
                    String text = docs.get(i).getText();
                    text = text.length() > REVIEW_CHUNK_CHARS ? text.substring(0, REVIEW_CHUNK_CHARS) + "…" : text;
                    review.append("<details><summary>Извор ").append(i + 1).append(": ")
                            .append(docs.get(i).getMetadata().get("section")).append("</summary>\n\n")
                            .append(quote(text)).append("\n\n</details>\n\n");
                }
            } catch (RuntimeException e) {
                review.append("(изворите не можеа да се прочитаат: ").append(e.getMessage()).append(")\n\n");
            }
            review.append("**БЕЗ RAG** (").append(String.format(Locale.ROOT, "%.1f", plainSeconds)).append(" s):\n\n")
                    .append(quote(withoutRag)).append("\n\n---\n\n");
        }
        return new Answers(csv.toString(), review.toString());
    }

    private String cityName(long cityId) {
        try {
            return cityService.getById(cityId).getName();
        } catch (RuntimeException e) {
            return "непознат";
        }
    }

    private static String quote(String text) {
        return "> " + (text == null ? "" : text.strip().replace("\n", "\n> "));
    }

    /** CSV ќелија во наводници; наводниците во текстот се дуплираат. */
    private static String cell(String text) {
        return "\"" + (text == null ? "" : text.replace("\"", "\"\"")) + "\"";
    }

    private static void sleep() {
        try {
            Thread.sleep(PAUSE_BETWEEN_LLM_CALLS_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
