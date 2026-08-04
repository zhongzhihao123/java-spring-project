package com.aiplatform.eclaw.dto;

import java.util.ArrayList;
import java.util.List;

public class ChatTracePayload {
    private String decision;
    private String summary;
    private String modelName;
    private Integer contextTokens;
    private List<String> skills = new ArrayList<>();
    private List<String> mcps = new ArrayList<>();
    private List<String> toolCalls = new ArrayList<>();

    public String getDecision() { return decision; }
    public void setDecision(String decision) { this.decision = decision; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public String getModelName() { return modelName; }
    public void setModelName(String modelName) { this.modelName = modelName; }
    public Integer getContextTokens() { return contextTokens; }
    public void setContextTokens(Integer contextTokens) { this.contextTokens = contextTokens; }
    public List<String> getSkills() { return skills; }
    public void setSkills(List<String> skills) { this.skills = skills; }
    public List<String> getMcps() { return mcps; }
    public void setMcps(List<String> mcps) { this.mcps = mcps; }
    public List<String> getToolCalls() { return toolCalls; }
    public void setToolCalls(List<String> toolCalls) { this.toolCalls = toolCalls; }
}
