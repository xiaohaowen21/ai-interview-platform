package interview.guide.modules.resume.service;

import interview.guide.common.ai.AdminRuntimeAiInvoker;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.modules.interview.model.ResumeAnalysisResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("简历评分服务测试")
class ResumeGradingServiceTest {

    private AdminRuntimeAiInvoker adminRuntimeAiInvoker;
    private ResumeGradingService service;

    @BeforeEach
    void setUp() throws Exception {
        adminRuntimeAiInvoker = mock(AdminRuntimeAiInvoker.class);
        Resource systemPrompt = new ByteArrayResource("system prompt".getBytes(StandardCharsets.UTF_8));
        Resource userPrompt = new ByteArrayResource("resume: {resumeText}".getBytes(StandardCharsets.UTF_8));
        service = new ResumeGradingService(adminRuntimeAiInvoker, 0.2, systemPrompt, userPrompt);
    }

    @Test
    @DisplayName("调用 AdminRuntimeAiInvoker，裁剪分数并按五项之和重算总分，归一化英文优先级")
    void clampsScoresRecomputesOverallAndNormalizesPriorities() {
        ResumeGradingService.ResumeAnalysisDto dto = new ResumeGradingService.ResumeAnalysisDto(
            12,
            new ResumeGradingService.ResumeScoreDetailDto(
                99,   // contentScore -> 15
                8,    // structureScore -> 8
                -5,   // skillMatchScore -> 0
                20,   // expressionScore -> 10
                55    // projectScore -> 40
            ),
            "整体不错",
            List.of("表达清晰", " ", ""),
            List.of(
                new ResumeGradingService.ResumeSuggestionDto("", "High", "项目描述偏空泛", "补充量化结果"),
                new ResumeGradingService.ResumeSuggestionDto("技能", "Medium", "", ""),
                new ResumeGradingService.ResumeSuggestionDto("项目", "Low", "项目缺少结果", null)
            )
        );
        when(adminRuntimeAiInvoker.invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            eq(ResumeGradingService.ResumeAnalysisDto.class),
            eq(ErrorCode.RESUME_ANALYSIS_FAILED),
            anyString(),
            anyString(),
            any(Logger.class)
        )).thenReturn(dto);

        ResumeAnalysisResponse response = service.analyzeResume("候选人简历内容");

        assertEquals(15, response.scoreDetail().contentScore());
        assertEquals(8, response.scoreDetail().structureScore());
        assertEquals(0, response.scoreDetail().skillMatchScore());
        assertEquals(10, response.scoreDetail().expressionScore());
        assertEquals(40, response.scoreDetail().projectScore());
        // 15 + 8 + 0 + 10 + 40 = 73，忽略 LLM 返回的错误总分 12
        assertEquals(73, response.overallScore());
        assertEquals(List.of("表达清晰"), response.strengths());
        assertEquals(3, response.suggestions().size());
        assertEquals("高", response.suggestions().get(0).priority());
        assertEquals("中", response.suggestions().get(1).priority());
        assertEquals("低", response.suggestions().get(2).priority());
        assertEquals("综合", response.suggestions().get(0).category());
        assertEquals("建议进一步完善", response.suggestions().get(1).issue());
        assertEquals("请补充与目标岗位相关的具体细节与量化结果。",
            response.suggestions().get(2).recommendation());

        verify(adminRuntimeAiInvoker).invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            eq(ResumeGradingService.ResumeAnalysisDto.class),
            eq(ErrorCode.RESUME_ANALYSIS_FAILED),
            anyString(),
            anyString(),
            any(Logger.class)
        );
    }

    @Test
    @DisplayName("AdminRuntimeAiInvoker 抛异常时向上抛出 BusinessException，而不是返回 0 分结果")
    void throwsBusinessExceptionWhenInvokerFails() {
        when(adminRuntimeAiInvoker.invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            eq(ResumeGradingService.ResumeAnalysisDto.class),
            eq(ErrorCode.RESUME_ANALYSIS_FAILED),
            anyString(),
            anyString(),
            any(Logger.class)
        )).thenThrow(new RuntimeException("connection timeout"));

        BusinessException exception = assertThrows(
            BusinessException.class,
            () -> service.analyzeResume("候选人简历内容")
        );

        assertEquals(ErrorCode.RESUME_ANALYSIS_FAILED.getCode(), exception.getCode());
        assertTrue(exception.getMessage() != null && !exception.getMessage().isBlank());
    }

    @Test
    @DisplayName("已有 BusinessException 原样向上抛出，保留原始错误码与提示")
    void preservesExistingBusinessException() {
        BusinessException original = new BusinessException(ErrorCode.AI_API_KEY_INVALID, "AI Key 无效");
        when(adminRuntimeAiInvoker.invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            eq(ResumeGradingService.ResumeAnalysisDto.class),
            eq(ErrorCode.RESUME_ANALYSIS_FAILED),
            anyString(),
            anyString(),
            any(Logger.class)
        )).thenThrow(original);

        BusinessException exception = assertThrows(
            BusinessException.class,
            () -> service.analyzeResume("候选人简历内容")
        );

        assertSame(original, exception);
    }
}
