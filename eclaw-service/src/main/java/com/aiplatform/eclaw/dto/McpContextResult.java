package com.aiplatform.eclaw.dto;

import java.util.ArrayList;
import java.util.List;

public class McpContextResult {
    private String context = "";
    private List<String> toolCalls = new ArrayList<>();

    public String getContext() { return context; }
    public void setContext(String context) { this.context = context; }
    public List<String> getToolCalls() { return toolCalls; }
    public void setToolCalls(List<String> toolCalls) { this.toolCalls = toolCalls; }
}
