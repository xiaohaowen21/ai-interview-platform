package interview.guide.modules.interview.service;

import interview.guide.common.ai.AdminRuntimeAiInvoker;
import interview.guide.common.exception.BusinessException;
import interview.guide.common.exception.ErrorCode;
import interview.guide.infrastructure.redis.InterviewSessionCache;
import interview.guide.infrastructure.redis.InterviewSessionCache.CachedSession;
import interview.guide.modules.interview.listener.EvaluateStreamProducer;
import interview.guide.modules.interview.model.InterviewMode;
import interview.guide.modules.interview.model.InterviewQuestionDTO;
import interview.guide.modules.interview.model.InterviewQuestionDTO.QuestionType;
import interview.guide.modules.interview.model.InterviewSessionDTO.SessionStatus;
import interview.guide.modules.interview.model.SubmitAnswerRequest;
import interview.guide.modules.resume.repository.ResumeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.Logger;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 面试对话与流程控制：已完成会话防重复提交、口头追问取舍、问题生成错误透传。
 */
@DisplayName("面试对话与流程控制测试")
@SuppressWarnings("unchecked")
class InterviewDialogueAndFlowTest {

    private static final String USER_ID = "7";
    private static final String SESSION_ID = "s1";

    private final ObjectMapper objectMapper = new ObjectMapper();

    private InterviewSessionCache sessionCache;
    private EvaluateStreamProducer evaluateStreamProducer;
    private InterviewPersistenceService persistenceService;
    private InterviewSessionService sessionService;

    @BeforeEach
    void setUp() {
        InterviewQuestionService questionService = mock(InterviewQuestionService.class);
        AnswerEvaluationService evaluationService = mock(AnswerEvaluationService.class);
        persistenceService = mock(InterviewPersistenceService.class);
        ResumeRepository resumeRepository = mock(ResumeRepository.class);
        sessionCache = mock(InterviewSessionCache.class);
        evaluateStreamProducer = mock(EvaluateStreamProducer.class);
        sessionService = new InterviewSessionService(
            questionService,
            evaluationService,
            persistenceService,
            resumeRepository,
            sessionCache,
            objectMapper,
            evaluateStreamProducer,
            mock(InterviewDialogueAiService.class)
        );
    }

    private CachedSession cachedSession(
        SessionStatus status,
        InterviewMode mode,
        List<InterviewQuestionDTO> questions
    ) {
        return new CachedSession(
            SESSION_ID,
            "简历文本",
            null,
            questions,
            0,
            status,
            objectMapper,
            mode,
            null
        );
    }

    @Test
    @DisplayName("已完成或已评估的会话再次提交答案会报错，且不会重复入队评估")
    void rejectsAnswersForFinishedSessions() throws Exception {
        List<InterviewQuestionDTO> questions = List.of(
            InterviewQuestionDTO.create(0, "介绍项目", QuestionType.PROJECT, "项目经历")
        );

        for (SessionStatus status : List.of(SessionStatus.COMPLETED, SessionStatus.EVALUATED)) {
            reset(sessionCache, evaluateStreamProducer, persistenceService);
            when(sessionCache.getSession(SESSION_ID)).thenReturn(Optional.of(
                cachedSession(status, InterviewMode.WRITTEN, questions)
            ));

            BusinessException exception = assertThrows(
                BusinessException.class,
                () -> sessionService.submitAnswer(
                    USER_ID,
                    new SubmitAnswerRequest(SESSION_ID, 0, "再补充一句")
                )
            );

            assertEquals(ErrorCode.INTERVIEW_ALREADY_COMPLETED.getCode(), exception.getCode());
            verifyNoInteractions(evaluateStreamProducer);
        }
    }

    @Test
    @DisplayName("口头面试说不知道/跳过时不追问，短的有效回答会追问")
    void oralFollowUpSkipsGiveUpButAsksForShortRealAnswer() throws Exception {
        InterviewQuestionDTO mainQuestion = InterviewQuestionDTO.create(
            0,
            "介绍你的项目",
            QuestionType.PROJECT,
            "项目经历",
            List.of("你如何验证缓存优化的效果？")
        );
        InterviewQuestionDTO nextMainQuestion = InterviewQuestionDTO.create(
            1,
            "说说你对并发的理解",
            QuestionType.JAVA_CONCURRENT,
            "专业基础"
        );

        when(sessionCache.getSession(SESSION_ID)).thenReturn(Optional.of(
            cachedSession(
                SessionStatus.IN_PROGRESS,
                InterviewMode.ORAL,
                List.of(mainQuestion, nextMainQuestion)
            )
        ));

        sessionService.submitAnswer(
            USER_ID,
            new SubmitAnswerRequest(SESSION_ID, 0, "不知道，跳过")
        );

        ArgumentCaptor<List<InterviewQuestionDTO>> giveUpCaptor = ArgumentCaptor.forClass(List.class);
        verify(sessionCache).updateQuestions(eq(SESSION_ID), giveUpCaptor.capture());
        List<InterviewQuestionDTO> afterGiveUp = giveUpCaptor.getValue();
        assertEquals(2, afterGiveUp.size());
        assertFalse(afterGiveUp.get(1).isFollowUp());
        assertEquals("说说你对并发的理解", afterGiveUp.get(1).question());

        clearInvocations(sessionCache);

        sessionService.submitAnswer(
            USER_ID,
            new SubmitAnswerRequest(SESSION_ID, 0, "用缓存优化过")
        );

        ArgumentCaptor<List<InterviewQuestionDTO>> realAnswerCaptor = ArgumentCaptor.forClass(List.class);
        verify(sessionCache).updateQuestions(eq(SESSION_ID), realAnswerCaptor.capture());
        List<InterviewQuestionDTO> afterRealAnswer = realAnswerCaptor.getValue();
        assertEquals(2, afterRealAnswer.size());
        assertTrue(afterRealAnswer.get(1).isFollowUp());
        assertEquals("你如何验证缓存优化的效果？", afterRealAnswer.get(1).question());
    }

    @Test
    @DisplayName("AI Key 无效时透传异常，临时错误时回退默认题目")
    void questionGenerationPropagatesInvalidKeyAndFallsBackOnTransientErrors() throws Exception {
        AdminRuntimeAiInvoker invoker = mock(AdminRuntimeAiInvoker.class);
        Resource systemPrompt = new ByteArrayResource(
            "你是一名面试官。".getBytes(StandardCharsets.UTF_8)
        );
        Resource userPrompt = new ByteArrayResource(
            ("题目数量：{questionCount}\n简历：{resumeText}\n历史：{historicalQuestions}")
                .getBytes(StandardCharsets.UTF_8)
        );
        InterviewQuestionService questionService = new InterviewQuestionService(
            invoker,
            systemPrompt,
            userPrompt,
            1
        );

        when(invoker.invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            any(Class.class),
            any(ErrorCode.class),
            anyString(),
            anyString(),
            any(Logger.class)
        )).thenThrow(new BusinessException(ErrorCode.AI_API_KEY_INVALID, "AI Key 无效"));

        BusinessException exception = assertThrows(
            BusinessException.class,
            () -> questionService.generateQuestions("简历内容", 3, null)
        );
        assertEquals(ErrorCode.AI_API_KEY_INVALID.getCode(), exception.getCode());

        reset(invoker);
        when(invoker.invokeStructured(
            anyString(),
            anyString(),
            anyDouble(),
            any(Class.class),
            any(ErrorCode.class),
            anyString(),
            anyString(),
            any(Logger.class)
        )).thenThrow(new RuntimeException("网络抖动"));

        List<InterviewQuestionDTO> fallback = questionService.generateQuestions("简历内容", 3, null);
        assertEquals(3, fallback.size());
    }
}
