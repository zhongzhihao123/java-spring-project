package com.aiplatform.eclaw.service;

import com.aiplatform.eclaw.dto.ActionIntent;
import com.aiplatform.eclaw.dto.ChatTracePayload;
import com.aiplatform.eclaw.dto.ChatResponsePayload;
import com.aiplatform.eclaw.dto.ChatStreamEvent;
import com.aiplatform.eclaw.dto.McpContextResult;
import com.aiplatform.eclaw.dto.PendingActionPayload;
import com.aiplatform.eclaw.entity.Agent;
import com.aiplatform.eclaw.entity.McpServer;
import com.aiplatform.eclaw.entity.ModelConfig;
import com.aiplatform.eclaw.entity.Session;
import com.aiplatform.eclaw.entity.Skill;
import com.aiplatform.eclaw.repository.McpServerRepository;
import com.aiplatform.eclaw.repository.ModelConfigRepository;
import com.aiplatform.eclaw.repository.SkillRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import java.util.stream.Collectors;

@Service
public class ChatService {

    private static final Logger logger = LoggerFactory.getLogger(ChatService.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    @Autowired
    private ModelConfigRepository modelRepo;
    @Autowired
    private SkillRepository skillRepo;
    @Autowired
    private McpServerRepository mcpRepo;
    @Autowired
    private ActionIntentService actionIntentService;
    @Autowired
    private ChatModePolicyService chatModePolicyService;
    @Autowired
    private ActionExecutionService actionExecutionService;
    @Autowired
    private PendingActionService pendingActionService;

    /**
     * 发送消息到LLM并获取回复
     */
    public ChatResponsePayload chat(Agent agent, Session session, Long modelId, String message, List<Long> skillIds, List<Long> mcpIds) {
        // 1. 确定使用的模型
        ModelConfig model = null;
        if (modelId != null) {
            model = modelRepo.findById(modelId).orElse(null);
        }
        if (model == null && agent.getModelId() != null) {
            model = modelRepo.findById(agent.getModelId()).orElse(null);
        }
        if (model == null) {
            model = modelRepo.findByIsEnabledTrue().stream().findFirst().orElse(null);
        }

        // 2. 构建系统提示词
        StringBuilder systemPrompt = new StringBuilder();
        if (agent.getSystemPrompt() != null && !agent.getSystemPrompt().isEmpty()) {
            systemPrompt.append(agent.getSystemPrompt());
        }
        // 加载技能提示词
        if (skillIds != null && !skillIds.isEmpty()) {
            List<Skill> skills = skillRepo.findAllById(skillIds);
            for (Skill skill : skills) {
                if (skill.getPrompt() != null && !skill.getPrompt().isEmpty()) {
                    systemPrompt.append("\n\n[").append(skill.getName()).append("]: ").append(skill.getPrompt());
                }
            }
        }

        McpContextResult mcpContextResult = buildMcpContext(mcpIds, message, systemPrompt);
        List<String> skillNames = resolveSkillNames(skillIds);
        List<String> mcpNames = resolveMcpNames(mcpIds);

        String mode = session != null && session.getSessionMode() != null ? session.getSessionMode() : "standard";
        String modelName = model != null ? model.getName() : "未配置";
        ActionIntent actionIntent = actionIntentService.detect(message);

        if (actionIntent != null) {
            if ("standard".equals(mode)) {
                Map<String, Object> execution = actionExecutionService.execute(PendingActionPayload.from(actionIntent));
                ChatResponsePayload response = ChatResponsePayload.message((String) execution.getOrDefault("content", "动作已执行"));
                response.setTokensUsed(estimateTokens(message));
                response.setModel(modelName);
                response.setTrace(buildTrace(
                    "direct_execute",
                    "标准模式检测到可执行动作，已直接执行并返回结果。",
                    modelName,
                    skillNames,
                    mcpNames,
                    mcpContextResult.getToolCalls(),
                    estimateTokens(mcpContextResult.getContext())
                ));
                return response;
            }
            if ("plan".equals(mode)) {
                ChatResponsePayload response = ChatResponsePayload.message(buildPlanResponse(actionIntent));
                response.setTokensUsed(estimateTokens(message));
                response.setModel(modelName);
                response.setTrace(buildTrace(
                    "plan_only",
                    "当前处于计划模式，已生成可执行方案，但不会直接执行副作用动作。",
                    modelName,
                    skillNames,
                    mcpNames,
                    mcpContextResult.getToolCalls(),
                    estimateTokens(mcpContextResult.getContext())
                ));
                return response;
            }

            ChatResponsePayload response = chatModePolicyService.evaluate(mode, actionIntent, buildPlanResponse(actionIntent));
            response.setTokensUsed(estimateTokens(message));
            response.setModel(modelName);
            response.setTrace(buildTrace(
                "approval_required",
                "检测到可能产生副作用的动作，已转为待确认，不直接执行。",
                modelName,
                skillNames,
                mcpNames,
                mcpContextResult.getToolCalls(),
                estimateTokens(mcpContextResult.getContext())
            ));
            return response;
        }

        // 4. 调用LLM（支持 MCP function calling）
        ChatResponsePayload result = new ChatResponsePayload();
        result.setResponseType("message");
        boolean preferContextOnly = shouldAnswerFromPrefetchedContext(message, mcpContextResult);

        if (model != null && model.getApiKey() != null && !model.getApiKey().isEmpty()) {
            try {
                if (mcpIds != null && !mcpIds.isEmpty() && !preferContextOnly) {
                    // 有 MCP 时使用 function calling 模式
                    ChatResponsePayload toolResult = callLLMWithTools(model, systemPrompt.toString(), message, mcpIds, null);
                    result.setContent(toolResult.getContent());
                    result.setTokensUsed(toolResult.getTokensUsed());
                    result.setModel(model.getName());
                    result.setTrace(buildTrace("direct_response", "已通过 MCP 工具调用获取信息并生成回复。", modelName, skillNames, mcpNames, new ArrayList<>(), 0));
                } else {
                    Map<String, Object> llmResponse = callLLM(model, systemPrompt.toString(), message);
                    result.setContent((String) llmResponse.get("content"));
                    result.setTokensUsed((Integer) llmResponse.get("tokensUsed"));
                    result.setModel(model.getName());
                    result.setTrace(buildTrace("direct_response", buildDirectResponseSummary(skillNames, mcpNames, mcpContextResult.getToolCalls(), estimateTokens(mcpContextResult.getContext())), modelName, skillNames, mcpNames, mcpContextResult.getToolCalls(), estimateTokens(mcpContextResult.getContext())));
                }
            } catch (Exception e) {
                logger.error("LLM call failed", e);
                result.setContent("LLM调用失败: " + e.getMessage() + "\n\n请检查模型配置中的API Key是否正确。");
                result.setTokensUsed(0);
                result.setModel(model.getName());
                result.setTrace(buildTrace("direct_response", "调用模型失败，已返回错误信息。", modelName, skillNames, mcpNames, new ArrayList<>(), 0));
            }
        } else {
            String agentName = agent.getName();
            result.setContent(buildSimulatedResponse(agentName, modelName, message, systemPrompt.toString(), ""));
            result.setTokensUsed(estimateTokens(message));
            result.setModel(modelName);
            result.setTrace(buildTrace("direct_response", "未配置模型 API Key，已使用模拟回复展示流程。", modelName, skillNames, mcpNames, new ArrayList<>(), 0));
        }

        return result;
    }

    public void streamChat(
        Agent agent,
        Session session,
        Long modelId,
        String message,
        List<Long> skillIds,
        List<Long> mcpIds,
        Consumer<ChatStreamEvent> sink
    ) {
        ModelConfig model = resolveModel(agent, modelId);
        StringBuilder systemPrompt = buildSystemPrompt(agent, skillIds, mcpIds, message);
        McpContextResult mcpContextResult = buildMcpContext(mcpIds, message, systemPrompt);
        List<String> skillNames = resolveSkillNames(skillIds);
        List<String> mcpNames = resolveMcpNames(mcpIds);
        String mode = session != null && session.getSessionMode() != null ? session.getSessionMode() : "standard";
        String modelName = model != null ? model.getName() : "未配置";
        ActionIntent actionIntent = actionIntentService.detect(message);

        try {
            if (actionIntent != null) {
                if ("confirm".equals(mode) || "plan_confirm".equals(mode)) {
                    ChatResponsePayload response = chatModePolicyService.evaluate(mode, actionIntent, buildPlanResponse(actionIntent));
                    response.setTokensUsed(estimateTokens(message));
                    response.setModel(modelName);
                    response.setTrace(buildTrace(
                        "approval_required",
                        "检测到可能产生副作用的动作，已转为待确认，不直接执行。",
                        modelName,
                        skillNames,
                        mcpNames,
                        mcpContextResult.getToolCalls(),
                        estimateTokens(mcpContextResult.getContext())
                    ));
                    if (session != null && response.getPendingAction() != null) {
                        Session updated = pendingActionService.storeWaiting(session, response.getPendingAction());
                        response.setSessionId(updated.getId());
                        response.setSessionMode(updated.getSessionMode());
                    }
                    sink.accept(new ChatStreamEvent("approval_required", response.toMap()));
                    sink.accept(new ChatStreamEvent("complete", response.toMap()));
                    return;
                }

                String content = "standard".equals(mode)
                    ? (String) actionExecutionService.execute(PendingActionPayload.from(actionIntent)).getOrDefault("content", "动作已执行")
                    : buildPlanResponse(actionIntent);

                ChatTracePayload trace = buildTrace(
                    "standard".equals(mode) ? "direct_execute" : "plan_only",
                    "standard".equals(mode)
                        ? "标准模式检测到可执行动作，已直接执行并返回结果。"
                        : "当前处于计划模式，已生成可执行方案，但不会直接执行副作用动作。",
                    modelName,
                    skillNames,
                    mcpNames,
                    mcpContextResult.getToolCalls(),
                    estimateTokens(mcpContextResult.getContext())
                );
                streamText(content, modelName, estimateTokens(message), trace, sink);
                return;
            }

            boolean preferContextOnly = shouldAnswerFromPrefetchedContext(message, mcpContextResult);
            if (model != null && model.getApiKey() != null && !model.getApiKey().isEmpty()) {
                if (mcpIds != null && !mcpIds.isEmpty() && !preferContextOnly) {
                    // 有 MCP 时使用 function calling 模式
                    ChatResponsePayload response = callLLMWithTools(model, systemPrompt.toString(), message, mcpIds, sink);
                    response.setModel(model.getName());
                    response.setTrace(buildTrace("direct_response", "已通过 MCP 工具调用获取信息并生成回复。", modelName, skillNames, mcpNames, new ArrayList<>(), 0));
                    sink.accept(new ChatStreamEvent("complete", response.toMap()));
                } else {
                    ChatResponsePayload response = callLLMStream(model, systemPrompt.toString(), message, sink);
                    response.setModel(model.getName());
                    response.setTrace(buildTrace("direct_response", buildDirectResponseSummary(skillNames, mcpNames, mcpContextResult.getToolCalls(), estimateTokens(mcpContextResult.getContext())), modelName, skillNames, mcpNames, mcpContextResult.getToolCalls(), estimateTokens(mcpContextResult.getContext())));
                    sink.accept(new ChatStreamEvent("complete", response.toMap()));
                }
            } else {
                String content = buildSimulatedResponse(agent.getName(), modelName, message, systemPrompt.toString(), mcpContextResult.getContext());
                ChatTracePayload trace = buildTrace(
                    "direct_response",
                    "未配置模型 API Key，已使用模拟回复展示流程。",
                    modelName,
                    skillNames,
                    mcpNames,
                    mcpContextResult.getToolCalls(),
                    estimateTokens(mcpContextResult.getContext())
                );
                streamText(content, modelName, estimateTokens(message), trace, sink);
            }
        } catch (Exception e) {
            sink.accept(new ChatStreamEvent("error", Map.of("message", e.getMessage())));
        }
    }

    private boolean shouldAnswerFromPrefetchedContext(String message, McpContextResult mcpContextResult) {
        if (mcpContextResult == null || mcpContextResult.getContext() == null || mcpContextResult.getContext().isEmpty()) {
            return false;
        }
        String lower = message == null ? "" : message.toLowerCase();
        boolean asksForTableList = lower.contains("哪些表")
            || lower.contains("表有哪些")
            || lower.contains("表列表")
            || lower.contains("表清单")
            || lower.contains("数据库的表")
            || lower.contains("所有表");
        boolean asksForStructure = lower.contains("架构")
            || lower.contains("架构图")
            || lower.contains("er")
            || lower.contains("关系图")
            || lower.contains("schema")
            || lower.contains("字段")
            || lower.contains("表结构");
        return asksForTableList || asksForStructure;
    }

    private String buildPlanResponse(ActionIntent actionIntent) {
        return "当前模式要求先规划后执行。\n\n建议动作：\n"
            + "- 类型：" + actionIntent.getType() + "\n"
            + "- 标题：" + actionIntent.getTitle() + "\n"
            + "- 摘要：" + actionIntent.getSummary() + "\n\n"
            + "如需继续执行，请进行确认。";
    }

    private ChatTracePayload buildTrace(
        String decision,
        String summary,
        String modelName,
        List<String> skillNames,
        List<String> mcpNames,
        List<String> toolCalls,
        Integer contextTokens
    ) {
        ChatTracePayload trace = new ChatTracePayload();
        trace.setDecision(decision);
        trace.setSummary(summary);
        trace.setModelName(modelName);
        trace.setSkills(skillNames);
        trace.setMcps(mcpNames);
        trace.setToolCalls(toolCalls != null ? toolCalls : new ArrayList<>());
        trace.setContextTokens(contextTokens);
        return trace;
    }

    private String buildDirectResponseSummary(
        List<String> skillNames,
        List<String> mcpNames,
        List<String> toolCalls,
        Integer contextTokens
    ) {
        boolean hasSkills = skillNames != null && !skillNames.isEmpty();
        boolean hasMcps = mcpNames != null && !mcpNames.isEmpty();
        boolean hasToolCalls = toolCalls != null && !toolCalls.isEmpty();
        boolean hasContext = contextTokens != null && contextTokens > 0;

        if (hasMcps && !hasToolCalls && !hasContext) {
            return hasSkills
                ? "已结合当前会话模式与技能提示生成回复，但本轮未从所选 MCP 获取到可用上下文。"
                : "本轮未从所选 MCP 获取到可用上下文，回复主要基于当前会话模式与通用对话能力生成。";
        }

        if (hasToolCalls || hasContext) {
            return hasSkills
                ? "已结合当前会话模式、技能提示与 MCP/工具上下文生成回复。"
                : "已结合当前会话模式与 MCP/工具上下文生成回复。";
        }

        if (hasSkills) {
            return "已结合当前会话模式与技能提示生成回复，当前未使用 MCP/工具上下文。";
        }

        return "当前未使用技能或 MCP/工具上下文，模型基于通用对话直接回复。";
    }

    private void streamText(String content, String modelName, int tokensUsed, ChatTracePayload trace, Consumer<ChatStreamEvent> sink) {
        StringBuilder emitted = new StringBuilder();
        int step = content.length() > 240 ? 6 : content.length() > 120 ? 4 : 2;
        for (int i = 0; i < content.length(); i += step) {
            String chunk = content.substring(i, Math.min(content.length(), i + step));
            emitted.append(chunk);
            sink.accept(new ChatStreamEvent("delta", Map.of("content", chunk)));
            try { Thread.sleep(28); } catch (InterruptedException ignored) {}
        }
        ChatResponsePayload response = ChatResponsePayload.message(emitted.toString());
        response.setTokensUsed(tokensUsed);
        response.setModel(modelName);
        response.setTrace(trace);
        sink.accept(new ChatStreamEvent("complete", response.toMap()));
    }

    private ModelConfig resolveModel(Agent agent, Long modelId) {
        ModelConfig model = null;
        if (modelId != null) {
            model = modelRepo.findById(modelId).orElse(null);
        }
        if (model == null && agent.getModelId() != null) {
            model = modelRepo.findById(agent.getModelId()).orElse(null);
        }
        if (model == null) {
            model = modelRepo.findByIsEnabledTrue().stream().findFirst().orElse(null);
        }
        return model;
    }

    private StringBuilder buildSystemPrompt(Agent agent, List<Long> skillIds, List<Long> mcpIds, String message) {
        StringBuilder systemPrompt = new StringBuilder();
        if (agent.getSystemPrompt() != null && !agent.getSystemPrompt().isEmpty()) {
            systemPrompt.append(agent.getSystemPrompt());
        }
        if (skillIds != null && !skillIds.isEmpty()) {
            List<Skill> skills = skillRepo.findAllById(skillIds);
            for (Skill skill : skills) {
                if (skill.getPrompt() != null && !skill.getPrompt().isEmpty()) {
                    systemPrompt.append("\n\n[").append(skill.getName()).append("]: ").append(skill.getPrompt());
                }
            }
        }
        if (mcpIds != null && !mcpIds.isEmpty()) {
            systemPrompt.append("\n\n[数据库工具使用规则]");
            systemPrompt.append(" 用户询问有哪些数据库时，优先使用 db_list_databases。");
            systemPrompt.append(" 用户询问有哪些表、表列表或表清单时，优先使用 db_list_tables，不要直接使用 db_query。");
            systemPrompt.append(" 用户询问某张表的字段或结构时，使用 db_describe_table。");
            systemPrompt.append(" 只有在用户明确要求查询记录、筛选数据，或直接给出 SQL 时，才使用 db_query。");
        }
        return systemPrompt;
    }

    private McpContextResult buildMcpContext(List<Long> mcpIds, String message, StringBuilder systemPrompt) {
        McpContextResult mcpContextResult = new McpContextResult();
        if (mcpIds != null && !mcpIds.isEmpty()) {
            logger.info("MCP IDs provided: {}", mcpIds);
            mcpContextResult = gatherMcpContext(mcpIds, message);
            logger.info("MCP context length: {}", mcpContextResult.getContext().length());
            if (!mcpContextResult.getContext().isEmpty()) {
                systemPrompt.append("\n\n[数据库工具信息]").append(mcpContextResult.getContext());
                systemPrompt.append("\n请根据以上数据库信息回答用户的问题。如果需要执行SQL查询，请直接提供SQL语句。");
            }
        }
        return mcpContextResult;
    }

    private List<String> resolveSkillNames(List<Long> skillIds) {
        if (skillIds == null || skillIds.isEmpty()) return new ArrayList<>();
        return skillRepo.findAllById(skillIds).stream()
            .map(Skill::getName)
            .filter(Objects::nonNull)
            .collect(Collectors.toList());
    }

    private List<String> resolveMcpNames(List<Long> mcpIds) {
        if (mcpIds == null || mcpIds.isEmpty()) return new ArrayList<>();
        return mcpRepo.findAllById(mcpIds).stream()
            .map(McpServer::getName)
            .filter(Objects::nonNull)
            .collect(Collectors.toList());
    }

    private ChatResponsePayload callLLMStream(ModelConfig model, String systemPrompt, String userMessage, Consumer<ChatStreamEvent> sink) throws Exception {
        String apiBase = model.getApiBase();
        if (apiBase.endsWith("/")) apiBase = apiBase.substring(0, apiBase.length() - 1);
        String urlStr = apiBase + "/chat/completions";

        List<Map<String, Object>> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        messages.add(Map.of("role", "user", "content", userMessage));

        Map<String, Object> body = new HashMap<>();
        body.put("model", model.getModelId());
        body.put("messages", messages);
        body.put("max_tokens", model.getMaxTokens() != null ? model.getMaxTokens() : 2048);
        body.put("temperature", model.getTemperature() != null ? model.getTemperature() : 0.7);
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));

        String jsonBody = mapper.writeValueAsString(body);
        logger.info("Calling streamed LLM: {} with model {}", urlStr, model.getModelId());

        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Accept", "text/event-stream");

        if ("claude".equals(model.getProvider())) {
            conn.setRequestProperty("x-api-key", model.getApiKey());
            conn.setRequestProperty("anthropic-version", "2023-06-01");
        } else {
            conn.setRequestProperty("Authorization", "Bearer " + model.getApiKey());
        }

        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }

        int status = conn.getResponseCode();
        InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (status >= 400) {
            String errorBody = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            throw new RuntimeException("LLM API error (HTTP " + status + "): " + errorBody.substring(0, Math.min(200, errorBody.length())));
        }

        StringBuilder fullContent = new StringBuilder();
        Integer totalTokens = null;
        try (java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String raw = line.substring(5).trim();
                if (raw.isEmpty() || "[DONE]".equals(raw)) continue;

                JsonNode node = mapper.readTree(raw);
                if (node.has("choices") && node.get("choices").size() > 0) {
                    JsonNode choice = node.get("choices").get(0);
                    if (choice.has("delta") && choice.get("delta").has("content")) {
                        String delta = choice.get("delta").get("content").asText();
                        fullContent.append(delta);
                        sink.accept(new ChatStreamEvent("delta", Map.of("content", delta)));
                    }
                }
                if (node.has("usage")) {
                    JsonNode usage = node.get("usage");
                    totalTokens = usage.has("total_tokens") ? usage.get("total_tokens").asInt() : null;
                }
            }
        }

        ChatResponsePayload response = ChatResponsePayload.message(fullContent.toString());
        response.setTokensUsed(totalTokens != null ? totalTokens : estimateTokens(userMessage) + estimateTokens(fullContent.toString()));
        response.setModel(model.getName());
        return response;
    }

    /**
     * 调用OpenAI兼容API
     */
    private Map<String, Object> callLLM(ModelConfig model, String systemPrompt, String userMessage) throws Exception {
        String apiBase = model.getApiBase();
        if (apiBase.endsWith("/")) apiBase = apiBase.substring(0, apiBase.length() - 1);
        String urlStr = apiBase + "/chat/completions";

        // 构建请求体
        List<Map<String, String>> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        messages.add(Map.of("role", "user", "content", userMessage));

        Map<String, Object> body = new HashMap<>();
        body.put("model", model.getModelId());
        body.put("messages", messages);
        body.put("max_tokens", model.getMaxTokens() != null ? model.getMaxTokens() : 2048);
        body.put("temperature", model.getTemperature() != null ? model.getTemperature() : 0.7);

        String jsonBody = mapper.writeValueAsString(body);
        logger.info("Calling LLM: {} with model {}", urlStr, model.getModelId());

        // 发送请求
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

        // Claude需要特殊处理
        if ("claude".equals(model.getProvider())) {
            conn.setRequestProperty("x-api-key", model.getApiKey());
            conn.setRequestProperty("anthropic-version", "2023-06-01");
        } else {
            conn.setRequestProperty("Authorization", "Bearer " + model.getApiKey());
        }

        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }

        int status = conn.getResponseCode();
        java.io.InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String responseBody = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        logger.info("LLM response status: {}, body length: {}", status, responseBody.length());

        if (status >= 400) {
            throw new RuntimeException("LLM API error (HTTP " + status + "): " + responseBody.substring(0, Math.min(200, responseBody.length())));
        }

        // 解析响应
        JsonNode node = mapper.readTree(responseBody);
        Map<String, Object> result = new HashMap<>();

        if (node.has("choices") && node.get("choices").size() > 0) {
            JsonNode choice = node.get("choices").get(0);
            if (choice.has("message") && choice.get("message").has("content")) {
                result.put("content", choice.get("message").get("content").asText());
            }
        }

        // Token统计
        if (node.has("usage")) {
            JsonNode usage = node.get("usage");
            int totalTokens = usage.has("total_tokens") ? usage.get("total_tokens").asInt() : 0;
            result.put("tokensUsed", totalTokens);
        } else {
            result.put("tokensUsed", estimateTokens(userMessage) + estimateTokens((String) result.getOrDefault("content", "")));
        }

        return result;
    }


    /**
     * 使用 OpenAI Function Calling 模式调用 LLM，支持 MCP 工具调用循环
     */
    private ChatResponsePayload callLLMWithTools(
            ModelConfig model, String systemPrompt, String userMessage,
            List<Long> mcpIds, Consumer<ChatStreamEvent> sink) throws Exception {
        
        // 1. 从 MCP server 获取可用工具定义
        List<Map<String, Object>> tools = new ArrayList<>();
        Map<Long, McpServer> mcpMap = new HashMap<>();
        if (mcpIds != null && !mcpIds.isEmpty()) {
            List<McpServer> mcps = mcpRepo.findAllById(mcpIds);
            for (McpServer mcp : mcps) {
                if (!"streamable_http".equals(mcp.getTransport()) || mcp.getServerUrl() == null) continue;
                mcpMap.put(mcp.getId(), mcp);
                List<Map<String, Object>> mcpTools = discoverMcpTools(mcp.getServerUrl());
                tools.addAll(mcpTools);
            }
        }

        // 2. 构建消息
        List<Map<String, Object>> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        messages.add(Map.of("role", "user", "content", userMessage));

        // 3. 第一次 LLM 调用（带 tools）
        Map<String, Object> llmResult = callLLMWithToolsRaw(model, messages, tools.isEmpty() ? null : tools);
        String content = (String) llmResult.get("content");
        Integer tokensUsed = (Integer) llmResult.get("tokensUsed");
        List<Map<String, Object>> toolCalls = (List<Map<String, Object>>) llmResult.get("toolCalls");

        // 4. 如果 LLM 请求调用工具，执行工具调用循环
        int maxRounds = 5; // 最多5轮工具调用
        int round = 0;
        List<String> traceToolCalls = new ArrayList<>();
        List<String> traceToolResults = new ArrayList<>();

        while (toolCalls != null && !toolCalls.isEmpty() && round < maxRounds) {
            round++;
            // 把 assistant 消息（含 tool_calls）加入消息列表
            Map<String, Object> assistantMsg = new HashMap<>();
            assistantMsg.put("role", "assistant");
            assistantMsg.put("content", content != null ? content : "");
            assistantMsg.put("tool_calls", toolCalls);
            messages.add(assistantMsg);

            // 执行每个 tool_call
            for (Map<String, Object> toolCall : toolCalls) {
                String id = (String) toolCall.get("id");
                Map<String, Object> function = (Map<String, Object>) toolCall.get("function");
                String funcName = (String) function.get("name");
                String argsJson = (String) function.get("arguments");

                traceToolCalls.add(funcName);
                if (sink != null) {
                    sink.accept(new ChatStreamEvent("delta", Map.of("content", "\n\n🔧 调用工具: " + funcName + "...\n")));
                }

                // 解析参数
                Map<String, Object> args = new HashMap<>();
                try {
                    args = mapper.readValue(argsJson, Map.class);
                } catch (Exception e) {
                    logger.warn("Failed to parse tool args: {}", argsJson);
                }

                // 查找对应的 MCP server 并调用
                String toolResult = executeMcpToolCall(mcpMap, funcName, args);
                traceToolResults.add(toolResult.length() > 200 ? toolResult.substring(0, 200) + "..." : toolResult);

                // 把工具结果加入消息列表
                Map<String, Object> toolMsg = new HashMap<>();
                toolMsg.put("role", "tool");
                toolMsg.put("tool_call_id", id);
                toolMsg.put("content", toolResult);
                messages.add(toolMsg);
            }

            // 再次调用 LLM（不带 tools，让模型基于工具结果生成回复）
            Map<String, Object> followUp = callLLMWithToolsRaw(model, messages, null);
            content = (String) followUp.get("content");
            Integer followUpTokens = (Integer) followUp.get("tokensUsed");
            if (followUpTokens != null) tokensUsed = (tokensUsed != null ? tokensUsed : 0) + followUpTokens;
            toolCalls = (List<Map<String, Object>>) followUp.get("toolCalls");
        }

        ChatResponsePayload response = ChatResponsePayload.message(content != null ? content : "");
        response.setTokensUsed(tokensUsed != null ? tokensUsed : estimateTokens(userMessage));
        response.setModel(model.getName());
        return response;
    }

    /**
     * 从 MCP server 发现可用工具，转换为 OpenAI function 格式
     */
    private List<Map<String, Object>> discoverMcpTools(String serverUrl) {
        List<Map<String, Object>> tools = new ArrayList<>();
        try {
            Map<String, Object> request = new HashMap<>();
            request.put("jsonrpc", "2.0");
            request.put("id", System.currentTimeMillis());
            request.put("method", "tools/list");
            request.put("params", Map.of());

            String jsonBody = mapper.writeValueAsString(request);
            URL url = new URL(serverUrl);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Accept", "application/json, text/event-stream");

            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }

            int status = conn.getResponseCode();
            if (status >= 200 && status < 300) {
                StringBuilder respBuilder = new StringBuilder();
                try (java.io.BufferedReader reader = new java.io.BufferedReader(
                        new java.io.InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    int emptyLineCount = 0;
                    while ((line = reader.readLine()) != null) {
                        respBuilder.append(line).append("\n");
                        if (line.trim().isEmpty()) {
                            emptyLineCount++;
                            if (emptyLineCount >= 2) break;
                        } else {
                            emptyLineCount = 0;
                        }
                    }
                }
                String resp = respBuilder.toString();
                for (String line : resp.split("\n")) {
                    if (line.startsWith("data:")) {
                        String json = line.substring(5).trim();
                        JsonNode node = mapper.readTree(json);
                        if (node.has("result") && node.get("result").has("tools")) {
                            JsonNode mcpTools = node.get("result").get("tools");
                            for (JsonNode tool : mcpTools) {
                                Map<String, Object> func = new HashMap<>();
                                func.put("type", "function");
                                Map<String, Object> function = new HashMap<>();
                                String toolName = tool.get("name").asText();
                                function.put("name", toolName);
                                function.put("description", enrichToolDescription(toolName, tool.has("description") ? tool.get("description").asText() : ""));
                                if (tool.has("inputSchema")) {
                                    function.put("parameters", mapper.convertValue(tool.get("inputSchema"), Map.class));
                                } else {
                                    function.put("parameters", Map.of("type", "object", "properties", Map.of()));
                                }
                                func.put("function", function);
                                tools.add(func);
                            }
                        }
                        break;
                    }
                }
            }
        } catch (Exception e) {
            logger.error("Failed to discover MCP tools from {}", serverUrl, e);
        }
        return tools;
    }

    private String enrichToolDescription(String toolName, String description) {
        String base = description == null ? "" : description.trim();
        String hint;
        if ("db_list_databases".equals(toolName)) {
            hint = " Use this when the user asks which databases are available.";
        } else if ("db_list_tables".equals(toolName)) {
            hint = " Use this when the user asks which tables exist or wants a table list. Do not use db_query for simple table listing questions.";
        } else if ("db_describe_table".equals(toolName)) {
            hint = " Use this when the user asks for columns or schema of a specific table.";
        } else if ("db_query".equals(toolName)) {
            hint = " Use this only when the user explicitly asks to query records, filter data, or provides SQL. Do not use it for simple table listing questions.";
        } else {
            hint = "";
        }
        return base.isEmpty() ? hint.trim() : base + hint;
    }

    /**
     * 执行 MCP 工具调用
     */
    private String executeMcpToolCall(Map<Long, McpServer> mcpMap, String toolName, Map<String, Object> args) {
        for (McpServer mcp : mcpMap.values()) {
            try {
                Map<String, Object> result = callMcpTool(mcp.getServerUrl(), toolName, args, null);
                if (result.containsKey("text")) {
                    return (String) result.get("text");
                }
                if (!result.isEmpty()) {
                    return mapper.writeValueAsString(result);
                }
            } catch (Exception e) {
                logger.warn("MCP tool {} failed on {}: {}", toolName, mcp.getName(), e.getMessage());
            }
        }
        return "工具调用失败：无法连接到 MCP 服务器";
    }

    /**
     * 带 tools 参数的 LLM 调用
     */
    private Map<String, Object> callLLMWithToolsRaw(ModelConfig model, List<Map<String, Object>> messages, List<Map<String, Object>> tools) throws Exception {
        String apiBase = model.getApiBase();
        if (apiBase.endsWith("/")) apiBase = apiBase.substring(0, apiBase.length() - 1);
        String urlStr = apiBase + "/chat/completions";

        Map<String, Object> body = new HashMap<>();
        body.put("model", model.getModelId());
        body.put("messages", messages);
        body.put("max_tokens", model.getMaxTokens() != null ? model.getMaxTokens() : 4096);
        body.put("temperature", model.getTemperature() != null ? model.getTemperature() : 0.7);
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }

        String jsonBody = mapper.writeValueAsString(body);
        URL url = new URL(urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(60000);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

        if ("claude".equals(model.getProvider())) {
            conn.setRequestProperty("x-api-key", model.getApiKey());
            conn.setRequestProperty("anthropic-version", "2023-06-01");
        } else {
            conn.setRequestProperty("Authorization", "Bearer " + model.getApiKey());
        }

        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }

        int status = conn.getResponseCode();
        java.io.InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String responseBody = new String(is.readAllBytes(), StandardCharsets.UTF_8);

        if (status >= 400) {
            throw new RuntimeException("LLM API error (HTTP " + status + "): " + responseBody.substring(0, Math.min(300, responseBody.length())));
        }

        JsonNode node = mapper.readTree(responseBody);
        Map<String, Object> result = new HashMap<>();

        if (node.has("choices") && node.get("choices").size() > 0) {
            JsonNode choice = node.get("choices").get(0);
            JsonNode message = choice.get("message");
            if (message.has("content") && !message.get("content").isNull()) {
                result.put("content", message.get("content").asText());
            }
            if (message.has("tool_calls") && message.get("tool_calls").isArray()) {
                List<Map<String, Object>> tcList = new ArrayList<>();
                for (JsonNode tc : message.get("tool_calls")) {
                    Map<String, Object> tcMap = new HashMap<>();
                    tcMap.put("id", tc.get("id").asText());
                    tcMap.put("type", "function");
                    Map<String, Object> func = new HashMap<>();
                    func.put("name", tc.get("function").get("name").asText());
                    func.put("arguments", tc.get("function").get("arguments").asText());
                    tcMap.put("function", func);
                    tcList.add(tcMap);
                }
                result.put("toolCalls", tcList);
            }
        }

        if (node.has("usage")) {
            JsonNode usage = node.get("usage");
            result.put("tokensUsed", usage.has("total_tokens") ? usage.get("total_tokens").asInt() : 0);
        } else {
            result.put("tokensUsed", 0);
        }

        return result;
    }

    /**
     * 模拟LLM回复
     */
    private String buildSimulatedResponse(String agentName, String modelName, String message, String systemPrompt, String mcpContext) {
        StringBuilder sb = new StringBuilder();
        sb.append("**[").append(agentName).append("]** 使用模型 `").append(modelName).append("` 回复：\n\n");

        // 如果有MCP上下文，显示数据库信息
        if (mcpContext != null && !mcpContext.isEmpty()) {
            sb.append("📊 **数据库信息**:\n");
            sb.append(mcpContext.replace("\n", "\n> ")).append("\n\n");
        }

        // 简单的关键词匹配生成回复
        String lower = message.toLowerCase();
        if (lower.contains("你好") || lower.contains("hello") || lower.contains("hi")) {
            sb.append("你好！我是").append(agentName).append("，很高兴为您服务。请问有什么可以帮助您的？");
        } else if (lower.contains("代码") || lower.contains("code") || lower.contains("编程")) {
            sb.append("关于代码方面的问题，我可以帮您：\n");
            sb.append("- 代码审查和重构建议\n");
            sb.append("- Bug定位和修复方案\n");
            sb.append("- 架构设计和最佳实践\n\n");
            sb.append("请提供具体的代码或描述您的需求。");
        } else if (lower.contains("文档") || lower.contains("document")) {
            sb.append("我可以帮您撰写各类文档：\n");
            sb.append("- 技术文档和API文档\n");
            sb.append("- 需求文档和设计文档\n");
            sb.append("- 会议纪要和工作总结\n\n");
            sb.append("请告诉我您需要什么类型的文档。");
        } else {
            sb.append("收到您的消息：\n> ").append(message).append("\n\n");
            sb.append("这是一个模拟回复。要获得真实的LLM回复，请在**模型管理**中配置API Key。");
        }

        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            sb.append("\n\n---\n*已加载系统提示词 (").append(systemPrompt.length()).append(" 字符)*");
        }

        return sb.toString();
    }

    /**
     * 收集MCP上下文信息
     */
    private McpContextResult gatherMcpContext(List<Long> mcpIds, String message) {
        StringBuilder context = new StringBuilder();
        List<String> toolCalls = new ArrayList<>();
        List<McpServer> mcps = mcpRepo.findAllById(mcpIds);
        logger.info("Gathering MCP context for {} servers", mcps.size());

        for (McpServer mcp : mcps) {
            if (!"streamable_http".equals(mcp.getTransport()) || mcp.getServerUrl() == null) {
                continue;
            }

            try {
                // 1. 获取数据库列表
                logger.info("Calling MCP tool db_list_databases on {}", mcp.getServerUrl());
                Map<String, Object> dbResult = callMcpTool(mcp.getServerUrl(), "db_list_databases", Map.of(), toolCalls);
                logger.info("db_list_databases result: {}", dbResult);
                if (dbResult.containsKey("text")) {
                    context.append("\n可用数据库:\n").append(dbResult.get("text"));
                }

                // 2. 获取表列表
                logger.info("Calling MCP tool db_list_tables on {}", mcp.getServerUrl());
                Map<String, Object> tablesResult = callMcpTool(mcp.getServerUrl(), "db_list_tables", Map.of(), toolCalls);
                logger.info("db_list_tables result: {}", tablesResult);
                if (tablesResult.containsKey("text")) {
                    context.append("\n数据库表:\n").append(tablesResult.get("text"));
                }

                // 3. 如果用户问的是具体表的结构，获取表结构
                if (message.contains("结构") || message.contains("schema") || message.contains("字段")) {
                    // 尝试从消息中提取表名
                    String tableName = extractTableName(message, tablesResult);
                    if (tableName != null) {
                        Map<String, Object> descResult = callMcpTool(mcp.getServerUrl(), "db_describe_table", Map.of("table", tableName), toolCalls);
                        if (descResult.containsKey("text")) {
                            context.append("\n表 ").append(tableName).append(" 结构:\n").append(descResult.get("text"));
                        }
                    }
                }

                // 4. 如果用户问的是数据查询，执行SQL
                if (message.contains("查询") || message.contains("select") || message.contains("SELECT") || message.contains("sql") || message.contains("SQL")) {
                    String sql = extractSqlFromMessage(message);
                    if (sql != null) {
                        Map<String, Object> queryResult = callMcpTool(mcp.getServerUrl(), "db_query", Map.of("sql", sql), toolCalls);
                        if (queryResult.containsKey("text")) {
                            context.append("\n查询结果:\n").append(queryResult.get("text"));
                        }
                    }
                }
            } catch (Exception e) {
                logger.error("MCP tool call failed for {}", mcp.getName(), e);
            }
        }

        McpContextResult result = new McpContextResult();
        result.setContext(context.toString());
        result.setToolCalls(toolCalls);
        return result;
    }

    /**
     * 调用MCP工具（带超时和SSE响应解析）
     */
    private Map<String, Object> callMcpTool(String serverUrl, String toolName, Map<String, Object> args, List<String> traceTools) throws Exception {
        logger.info("Calling MCP tool {} on {}", toolName, serverUrl);
        if (traceTools != null) {
            traceTools.add(toolName);
        }
        URL url = new URL(serverUrl);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(5000);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "application/json, text/event-stream");

        // 构建MCP工具调用请求
        Map<String, Object> request = new HashMap<>();
        request.put("jsonrpc", "2.0");
        request.put("id", System.currentTimeMillis());
        request.put("method", "tools/call");
        Map<String, Object> params = new HashMap<>();
        params.put("name", toolName);
        params.put("arguments", args);
        request.put("params", params);

        String jsonBody = mapper.writeValueAsString(request);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }

        int status = conn.getResponseCode();
        if (status >= 200 && status < 300) {
            // 使用BufferedReader逐行读取，避免readAllBytes()因连接不关闭而阻塞
            StringBuilder respBuilder = new StringBuilder();
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                int emptyLineCount = 0;
                while ((line = reader.readLine()) != null) {
                    respBuilder.append(line).append("\n");
                    if (line.trim().isEmpty()) {
                        emptyLineCount++;
                        if (emptyLineCount >= 2) break; // SSE结束标志
                    } else {
                        emptyLineCount = 0;
                    }
                }
            }
            String resp = respBuilder.toString();
            // 解析SSE响应
            for (String line : resp.split("\n")) {
                if (line.startsWith("data:")) {
                    String json = line.substring(5).trim();
                    JsonNode node = mapper.readTree(json);
                    if (node.has("result") && node.get("result").has("content")) {
                        JsonNode content = node.get("result").get("content");
                        if (content.isArray() && content.size() > 0) {
                            String text = content.get(0).get("text").asText();
                            // 尝试解析为JSON
                            try {
                                JsonNode resultNode = mapper.readTree(text);
                                Map<String, Object> result = new HashMap<>();
                                resultNode.fields().forEachRemaining(e -> result.put(e.getKey(), e.getValue().toString()));
                                return result;
                            } catch (Exception e) {
                                return Map.of("text", text);
                            }
                        }
                    } else if (node.has("error")) {
                        logger.warn("MCP tool {} error: {}", toolName, node.get("error"));
                    }
                    break;
                }
            }
        } else {
            logger.warn("MCP HTTP error: status={}", status);
        }
        return Map.of();
    }

    /**
     * 从消息中提取表名
     */
    private String extractTableName(String message, Map<String, Object> tablesResult) {
        // 简单的表名提取逻辑
        String[] keywords = {"表", "table", "Table"};
        for (String keyword : keywords) {
            int idx = message.indexOf(keyword);
            if (idx >= 0) {
                // 提取关键词后面的内容
                String after = message.substring(idx + keyword.length()).trim();
                // 取第一个空格或标点之前的内容
                int end = after.indexOf(' ');
                if (end < 0) end = after.indexOf('，');
                if (end < 0) end = after.indexOf('。');
                if (end < 0) end = after.length();
                if (end > 0) {
                    return after.substring(0, end).trim();
                }
            }
        }
        return null;
    }

    /**
     * 从消息中提取SQL
     */
    private String extractSqlFromMessage(String message) {
        // 尝试提取SQL语句
        String lower = message.toLowerCase();
        int selectIdx = lower.indexOf("select");
        if (selectIdx >= 0) {
            // 提取SELECT语句
            String sql = message.substring(selectIdx);
            // 去除末尾的标点
            sql = sql.replaceAll("[。？?！!]$", "").trim();
            return sql;
        }
        return null;
    }

    /**
     * 估算token数
     */
    private int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        // 粗略估算：中文1字≈2token，英文1词≈1.3token
        int chineseChars = 0;
        int englishWords = 0;
        for (char c : text.toCharArray()) {
            if (Character.toString(c).matches("[\\u4e00-\\u9fa5]")) {
                chineseChars++;
            }
        }
        englishWords = text.split("\\s+").length;
        return (int) (chineseChars * 1.5 + englishWords * 1.3) + 10;
    }

    /**
     * 测试模型连接是否可用
     */
    public Map<String, Object> testModelConnection(ModelConfig model) {
        Map<String, Object> result = new HashMap<>();
        long startTime = System.currentTimeMillis();

        try {
            String apiBase = model.getApiBase();
            if (apiBase == null || apiBase.isEmpty()) {
                result.put("success", false);
                result.put("message", "API地址未配置");
                return result;
            }
            if (model.getApiKey() == null || model.getApiKey().isEmpty()) {
                result.put("success", false);
                result.put("message", "API Key未配置");
                return result;
            }

            if (apiBase.endsWith("/")) apiBase = apiBase.substring(0, apiBase.length() - 1);
            String urlStr = apiBase + "/chat/completions";

            List<Map<String, String>> messages = new ArrayList<>();
            messages.add(Map.of("role", "user", "content", "Say 'OK' in one word."));

            Map<String, Object> body = new HashMap<>();
            body.put("model", model.getModelId());
            body.put("messages", messages);
            body.put("max_tokens", 10);
            body.put("temperature", 0.1);

            String jsonBody = mapper.writeValueAsString(body);

            URL url = new URL(urlStr);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(15000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

            if ("claude".equals(model.getProvider())) {
                conn.setRequestProperty("x-api-key", model.getApiKey());
                conn.setRequestProperty("anthropic-version", "2023-06-01");
            } else {
                conn.setRequestProperty("Authorization", "Bearer " + model.getApiKey());
            }

            try (OutputStream os = conn.getOutputStream()) {
                os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
            }

            long latency = System.currentTimeMillis() - startTime;
            int status = conn.getResponseCode();
            InputStream is = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String responseBody = new String(is.readAllBytes(), StandardCharsets.UTF_8);

            result.put("latency", latency);

            if (status >= 200 && status < 300) {
                result.put("success", true);
                result.put("statusCode", status);
                // 尝试解析回复内容
                try {
                    JsonNode node = mapper.readTree(responseBody);
                    if (node.has("choices") && node.get("choices").size() > 0) {
                        String reply = node.get("choices").get(0).get("message").get("content").asText();
                        result.put("reply", reply.trim());
                        result.put("message", "连接成功");
                    }
                } catch (Exception e) {
                    result.put("message", "连接成功 (响应格式异常)");
                }
            } else {
                result.put("success", false);
                result.put("statusCode", status);
                String errMsg = responseBody.length() > 200 ? responseBody.substring(0, 200) + "..." : responseBody;
                result.put("error", errMsg);
                if (status == 401) {
                    result.put("message", "认证失败，请检查API Key");
                } else if (status == 404) {
                    result.put("message", "接口不存在，请检查API地址");
                } else if (status == 429) {
                    result.put("message", "请求频率过高，请稍后重试");
                } else {
                    result.put("message", "请求失败 (HTTP " + status + ")");
                }
            }
        } catch (java.net.ConnectException | java.net.SocketTimeoutException e) {
            result.put("success", false);
            result.put("latency", System.currentTimeMillis() - startTime);
            result.put("message", "连接超时，请检查API地址和网络");
        } catch (java.net.UnknownHostException e) {
            result.put("success", false);
            result.put("latency", System.currentTimeMillis() - startTime);
            result.put("message", "无法解析域名，请检查API地址");
        } catch (Exception e) {
            result.put("success", false);
            result.put("latency", System.currentTimeMillis() - startTime);
            result.put("message", "测试失败: " + e.getMessage());
        }

        return result;
    }
}
