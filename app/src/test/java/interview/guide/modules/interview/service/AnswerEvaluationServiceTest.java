package interview.guide.modules.interview.service;

import interview.guide.common.ai.AdminRuntimeAiInvoker;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.interview.model.InterviewQuestionDTO;
import interview.guide.modules.interview.model.InterviewQuestionDTO.QuestionType;
import interview.guide.modules.interview.model.InterviewReportDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@DisplayName("面试答案评估服务测试")
class AnswerEvaluationServiceTest {

    private static final String REPORT_DTO_CLASS =
        "interview.guide.modules.interview.service.AnswerEvaluationService$EvaluationReportDTO";
    private static final String SUMMARY_DTO_CLASS =
        "interview.guide.modules.interview.service.AnswerEvaluationService$FinalSummaryDTO";

    private static final String SUMMARY_JSON = """
        {
          "overallFeedback": "综合总结",
          "strengths": ["综合优势"],
          "improvements": ["综合改进"]
        }
        """;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final List<String> capturedUserPrompts = new CopyOnWriteArrayList<>();
    private AdminRuntimeAiInvoker adminRuntimeAiInvoker;
    private Resource systemPrompt;
    private Resource userPrompt;
    private Resource summarySystemPrompt;
    private Resource summaryUserPrompt;
    private AnswerEvaluationService service;

    @BeforeEach
    void setUp() throws Exception {
        adminRuntimeAiInvoker = mock(AdminRuntimeAiInvoker.class);
        doAnswer(invocation -> {
            String userPrompt = invocation.getArgument(1);
            capturedUserPrompts.add(userPrompt);
            Class<?> responseType = invocation.getArgument(3);
            if (responseType.getName().endsWith("$FinalSummaryDTO")) {
                return readDto(SUMMARY_DTO_CLASS, SUMMARY_JSON);
            }
            return readDto(REPORT_DTO_CLASS, buildBatchReportJson(userPrompt));
        }).when(adminRuntimeAiInvoker).invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            any(Class.class),
            any(ErrorCode.class),
            anyString(),
            anyString(),
            any(Logger.class)
        );

        systemPrompt = new ByteArrayResource("system prompt".getBytes(StandardCharsets.UTF_8));
        userPrompt = new ByteArrayResource(
            "resume:\n{resumeText}\nqa:\n{qaRecords}".getBytes(StandardCharsets.UTF_8)
        );
        summarySystemPrompt = new ByteArrayResource(
            "summary system".getBytes(StandardCharsets.UTF_8)
        );
        summaryUserPrompt = new ByteArrayResource(
            "summary resume:\n{resumeText}".getBytes(StandardCharsets.UTF_8)
        );
        service = createService(8);
    }

    @Test
    @DisplayName("单批次已有可用总结时跳过二次汇总，并完整保留超过 500 字的简历")
    void skipsSummaryForSingleBatchWithUsableSummaryAndKeepsLongResume() {
        String resumeText = "项目经历-" + "甲".repeat(1000) + "-简历尾部标记";
        List<InterviewQuestionDTO> questions = List.of(
            question(0, "问题一"),
            question(1, "问题二")
        );

        InterviewReportDTO report = service.evaluateInterview("session-single", resumeText, questions);

        verify(adminRuntimeAiInvoker, times(1)).invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            any(Class.class),
            any(ErrorCode.class),
            anyString(),
            anyString(),
            any(Logger.class)
        );
        assertEquals(1, capturedUserPrompts.size());
        assertTrue(capturedUserPrompts.get(0).contains(resumeText));
        assertEquals("批次整体评价", report.overallFeedback());
        assertEquals(List.of("条理清晰"), report.strengths());
        assertEquals(List.of("补充细节"), report.improvements());
    }

    @Test
    @DisplayName("超过 3000 字的简历只保留前 3000 字并追加省略号")
    void truncatesResumeLongerThanMaxContextToThreeThousandChars() {
        String keptPrefix = "前".repeat(2999) + "甲";
        String truncatedSuffix = "乙".repeat(200);
        String resumeText = keptPrefix + truncatedSuffix;

        service.evaluateInterview(
            "session-long-resume",
            resumeText,
            List.of(question(0, "问题一"))
        );

        assertEquals(1, capturedUserPrompts.size());
        String prompt = capturedUserPrompts.get(0);
        assertTrue(prompt.contains(keptPrefix + "..."));
        assertFalse(prompt.contains("甲乙"));
    }

    @Test
    @DisplayName("多批次并行评估按原始题目顺序合并，并额外调用一次总结")
    void evaluatesMultipleBatchesInParallelAndKeepsQuestionOrder() throws Exception {
        String resumeText = "简历内容";
        List<InterviewQuestionDTO> questions = List.of(
            question(0, "问题一"),
            question(1, "问题二"),
            question(2, "问题三")
        );
        service = createService(2);

        InterviewReportDTO report = service.evaluateInterview("session-multi", resumeText, questions);

        verify(adminRuntimeAiInvoker, times(3)).invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            any(Class.class),
            any(ErrorCode.class),
            anyString(),
            anyString(),
            any(Logger.class)
        );
        assertEquals(3, capturedUserPrompts.size());
        assertEquals(
            List.of(0, 1, 2),
            report.questionDetails().stream()
                .map(InterviewReportDTO.QuestionEvaluation::questionIndex)
                .toList()
        );
        assertEquals("综合总结", report.overallFeedback());
    }

    private AnswerEvaluationService createService(int batchSize) throws Exception {
        return new AnswerEvaluationService(
            adminRuntimeAiInvoker,
            systemPrompt,
            userPrompt,
            summarySystemPrompt,
            summaryUserPrompt,
            batchSize
        );
    }

    private InterviewQuestionDTO question(int index, String questionText) {
        return InterviewQuestionDTO
            .create(index, questionText, QuestionType.PROJECT, "项目经历")
            .withAnswer("这是第" + (index + 1) + "题的回答");
    }

    private Object readDto(String className, String json) throws Exception {
        return objectMapper.readValue(json, Class.forName(className));
    }

    private String buildBatchReportJson(String userPrompt) {
        List<Integer> questionIndexes = new ArrayList<>();
        Matcher matcher = Pattern.compile("问题(\\d+) \\[").matcher(userPrompt);
        while (matcher.find()) {
            questionIndexes.add(Integer.parseInt(matcher.group(1)) - 1);
        }

        List<String> evaluations = questionIndexes.stream()
            .map(index -> """
                {
                  "questionIndex": %d,
                  "score": 80,
                  "feedback": "反馈%d",
                  "referenceAnswer": "参考回答",
                  "keyPoints": ["要点"]
                }
                """.formatted(index, index))
            .toList();

        return """
            {
              "overallScore": 80,
              "overallFeedback": "批次整体评价",
              "strengths": ["条理清晰"],
              "improvements": ["补充细节"],
              "questionEvaluations": [%s],
              "referenceAnswers": []
            }
            """.formatted(String.join(",", evaluations));
    }
}
