package interview.guide.modules.resume.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import interview.guide.common.ai.AdminRuntimeAiInvoker;
import interview.guide.common.ai.AiErrorMessageHelper;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.interview.model.ResumeAnalysisResponse;
import interview.guide.modules.interview.model.ResumeAnalysisResponse.ScoreDetail;
import interview.guide.modules.interview.model.ResumeAnalysisResponse.Suggestion;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

@Slf4j
@Service
public class ResumeGradingService {

    private static final int PROJECT_FULL_MARK = 40;
    private static final int SKILL_MATCH_FULL_MARK = 20;
    private static final int CONTENT_FULL_MARK = 15;
    private static final int STRUCTURE_FULL_MARK = 15;
    private static final int EXPRESSION_FULL_MARK = 10;
    private static final int OVERALL_FULL_MARK = 100;

    private static final String DEFAULT_CATEGORY = "综合";
    private static final String DEFAULT_ISSUE = "建议进一步完善";
    private static final String DEFAULT_RECOMMENDATION = "请补充与目标岗位相关的具体细节与量化结果。";
    private static final String DEFAULT_SUMMARY = "暂无总结";

    private final AdminRuntimeAiInvoker adminRuntimeAiInvoker;
    private final String systemPromptTemplate;
    private final String userPromptTemplate;
    private final double temperature;

    public ResumeGradingService(
        AdminRuntimeAiInvoker adminRuntimeAiInvoker,
        @Value("${spring.ai.openai.chat.options.temperature:0.2}") double temperature,
        @Value("classpath:prompts/resume-analysis-system.st") Resource systemPromptResource,
        @Value("classpath:prompts/resume-analysis-user.st") Resource userPromptResource
    ) throws IOException {
        this.adminRuntimeAiInvoker = adminRuntimeAiInvoker;
        this.temperature = temperature;
        this.systemPromptTemplate = systemPromptResource.getContentAsString(StandardCharsets.UTF_8);
        this.userPromptTemplate = userPromptResource.getContentAsString(StandardCharsets.UTF_8);
    }

    public ResumeAnalysisResponse analyzeResume(String resumeText) {
        // AI辅助生成：DeepSeek-R1, 2026-05-05
        log.info("Start resume analysis, length: {}", resumeText.length());
        try {
            ResumeAnalysisDto dto = adminRuntimeAiInvoker.invokeStructured(
                buildSystemPrompt(),
                buildUserPrompt(resumeText),
                temperature,
                ResumeAnalysisDto.class,
                ErrorCode.RESUME_ANALYSIS_FAILED,
                "简历分析失败：",
                "简历分析",
                log
            );
            ResumeAnalysisResponse response = toAnalysisResponse(dto, resumeText);
            log.info("Resume analysis finished. Score: {}", response.overallScore());
            return response;
        } catch (BusinessException exception) {
            // 保留已经带有业务语义与用户提示的异常，交给上层标记 FAILED 并触发重试
            throw exception;
        } catch (Exception exception) {
            log.error("Resume analysis failed: {}", exception.getMessage(), exception);
            throw new BusinessException(
                ErrorCode.RESUME_ANALYSIS_FAILED,
                AiErrorMessageHelper.toUserMessage(
                    exception.getMessage(),
                    "简历分析暂时不可用，请稍后重试；如持续失败请联系管理员。"
                )
            );
        }
    }

    private String buildSystemPrompt() {
        return systemPromptTemplate + """

Return JSON only. Do not wrap in markdown or add extra explanation.
Output must strictly follow this schema:
{
  "overallScore": 0,
  "scoreDetail": {
    "contentScore": 0,
    "structureScore": 0,
    "skillMatchScore": 0,
    "expressionScore": 0,
    "projectScore": 0
  },
  "summary": "",
  "strengths": [""],
  "suggestions": [
    {
      "category": "",
      "priority": "",
      "issue": "",
      "recommendation": ""
    }
  ]
}
""";
    }

    private String buildUserPrompt(String resumeText) {
        return userPromptTemplate.replace("{resumeText}", resumeText);
    }

    private ResumeAnalysisResponse toAnalysisResponse(ResumeAnalysisDto dto, String originalText) {
        if (dto == null) {
            throw new BusinessException(ErrorCode.RESUME_ANALYSIS_FAILED, "AI 未返回可用的简历分析结果。");
        }

        ResumeScoreDetailDto detail = dto.scoreDetail();
        int contentScore = clampDimension(detail == null ? null : detail.contentScore(), CONTENT_FULL_MARK);
        int structureScore = clampDimension(detail == null ? null : detail.structureScore(), STRUCTURE_FULL_MARK);
        int skillMatchScore = clampDimension(detail == null ? null : detail.skillMatchScore(), SKILL_MATCH_FULL_MARK);
        int expressionScore = clampDimension(detail == null ? null : detail.expressionScore(), EXPRESSION_FULL_MARK);
        int projectScore = clampDimension(detail == null ? null : detail.projectScore(), PROJECT_FULL_MARK);

        // 总分由 Java 根据五个已裁剪维度确定性地求和，避免采信模型错误的算术结果
        int overallScore = clamp(
            projectScore + skillMatchScore + contentScore + structureScore + expressionScore,
            0,
            OVERALL_FULL_MARK
        );

        ScoreDetail scoreDetail = new ScoreDetail(
            contentScore,
            structureScore,
            skillMatchScore,
            expressionScore,
            projectScore
        );

        List<String> strengths = dto.strengths() == null
            ? List.of()
            : dto.strengths().stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(item -> !item.isBlank())
                .toList();

        List<Suggestion> suggestions = dto.suggestions() == null
            ? List.of()
            : dto.suggestions().stream()
                .filter(Objects::nonNull)
                .map(this::toSuggestion)
                .toList();

        return new ResumeAnalysisResponse(
            overallScore,
            scoreDetail,
            normalizeText(dto.summary(), DEFAULT_SUMMARY),
            strengths,
            suggestions,
            originalText
        );
    }

    private Suggestion toSuggestion(ResumeSuggestionDto dto) {
        return new Suggestion(
            normalizeText(dto.category(), DEFAULT_CATEGORY),
            normalizePriority(dto.priority()),
            normalizeText(dto.issue(), DEFAULT_ISSUE),
            normalizeText(dto.recommendation(), DEFAULT_RECOMMENDATION)
        );
    }

    private String normalizePriority(String rawPriority) {
        String value = rawPriority == null ? "" : rawPriority.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "high", "高", "p0", "p1" -> "高";
            case "low", "低", "p3" -> "低";
            default -> "中";
        };
    }

    private String normalizeText(String rawValue, String fallback) {
        if (rawValue == null) {
            return fallback;
        }
        String value = rawValue.trim();
        return value.isEmpty() ? fallback : value;
    }

    private int clampDimension(Integer rawScore, int fullMark) {
        if (rawScore == null) {
            return 0;
        }
        return clamp(rawScore, 0, fullMark);
    }

    private int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ResumeAnalysisDto(
        Integer overallScore,
        ResumeScoreDetailDto scoreDetail,
        String summary,
        List<String> strengths,
        List<ResumeSuggestionDto> suggestions
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ResumeScoreDetailDto(
        Integer contentScore,
        Integer structureScore,
        Integer skillMatchScore,
        Integer expressionScore,
        Integer projectScore
    ) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ResumeSuggestionDto(
        String category,
        String priority,
        String issue,
        String recommendation
    ) {
    }
}
