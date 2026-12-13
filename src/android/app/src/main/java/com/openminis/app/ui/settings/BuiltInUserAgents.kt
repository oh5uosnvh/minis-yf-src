package com.openminis.app.ui.settings

internal data class UserAgentPreset(val name: String, val value: String)

// Versioned examples. Some tools use different identifiers per SDK or transport.
internal val builtInUserAgents = listOf(
    // https://github.com/anthropics/claude-code/issues/80191
    UserAgentPreset("Claude Code", "claude-cli/2.1.205 (external, cli)"),
    // openai/codex @2a8c2874, core/src/{default_client,terminal}.rs
    UserAgentPreset("OpenAI Codex CLI", "codex_cli_rs/0.177.4 (Ubuntu 24.04; x86_64) xterm-256color"),
    // https://github.com/google-gemini/gemini-cli/blob/main/docs/cli/telemetry.md
    UserAgentPreset("Gemini CLI", "GeminiCLI/0.34.0/gemini-pro (linux; x64)"),
    // anomalyco/opencode @86b2002d, packages/opencode/src/session/llm.ts
    UserAgentPreset("OpenCode", "opencode/1.19.6"),
    // Aider-AI/aider requirements.txt -> LiteLLM sync OpenAI -> openai-python _base_client.py
    UserAgentPreset("Aider · OpenAI Python", "OpenAI/Python 2.28.0"),
    // https://forum.cursor.com/t/mcp-client-re-opens-get-stream-indefinitely-after-http-405/172751
    UserAgentPreset("Cursor · MCP", "cursor/1.0.0"),
    // https://github.com/continuedev/continue/pull/8532
    UserAgentPreset("Continue CLI", "Continue-CLI/1.5.47"),
    // cline/cline sdk/packages/llms/src/providers/request-headers.ts
    UserAgentPreset("Cline CLI", "Cline/3.0.76"),
    // https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/User-Agent
    UserAgentPreset("Chrome · Windows", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"),
    UserAgentPreset("Chrome · macOS", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/143.0.0.0 Safari/537.36"),
    UserAgentPreset("Firefox · Windows", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:143.0) Gecko/20100101 Firefox/143.0"),
)
