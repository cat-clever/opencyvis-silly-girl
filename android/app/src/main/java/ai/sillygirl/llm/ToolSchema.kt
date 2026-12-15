package ai.sillygirl.llm

import ai.sillygirl.browser.BrowserAction
import ai.sillygirl.engine.LlmPrompts
import org.json.JSONArray
import org.json.JSONObject

object ToolSchema {

    /** Which tool contract a request uses. */
    enum class Mode { MAIN, SUB_AGENT }

    private val MAIN_ACTIONS = listOf(
        "tap", "open_app", "list_apps", "swipe", "key_event", "type_text", "wait",
        "finish", "fail", "ask_user", "handoff_user", "note", "remember", "memory",
        "save_routine", "shell", "load_skill", "browser_use", "delegate", "acp",
        "send_remote_im", "notify_user", "web_remote", "proxy",
    )

    private val SUB_AGENT_ACTIONS = listOf(
        "shell", "note", "remember", "memory", "finish", "fail", "delegate", "acp",
        "send_remote_im", "notify_user", "web_remote", "proxy",
    )

    fun phoneActionTool(mode: Mode = Mode.MAIN): JSONObject {
        val actions = if (mode == Mode.SUB_AGENT) SUB_AGENT_ACTIONS else MAIN_ACTIONS
        val description = if (mode == Mode.SUB_AGENT) {
            LlmPrompts.subAgentToolDescription()
        } else {
            LlmPrompts.toolDescription()
        }
        return JSONObject().apply {
            put("type", "function")
            put("function", JSONObject().apply {
            put("name", "phone_action")
            put("description", description)
            put("parameters", JSONObject().apply {
                put("type", "object")
                put("properties", JSONObject().apply {
                    put("thought", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("thought"))
                    })
                    put("action_type", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            actions.forEach { put(it) }
                        })
                        put("description", LlmPrompts.paramDescription("action_type"))
                    })
                    put("x", JSONObject().apply {
                        put("type", "integer")
                        put("description", LlmPrompts.paramDescription("x"))
                    })
                    put("y", JSONObject().apply {
                        put("type", "integer")
                        put("description", LlmPrompts.paramDescription("y"))
                    })
                    put("app_name", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("app_name"))
                    })
                    put("direction", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            put("up")
                            put("down")
                            put("left")
                            put("right")
                        })
                        put("description", LlmPrompts.paramDescription("direction"))
                    })
                    put("key", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            put("back")
                            put("home")
                            put("enter")
                            put("recent")
                        })
                        put("description", LlmPrompts.paramDescription("key"))
                    })
                    put("text", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("text"))
                    })
                    put("reason", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("reason"))
                    })
                    put("reply", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("reply"))
                    })
                    put("question", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("question"))
                    })
                    put("options", JSONObject().apply {
                        put("type", "array")
                        put("items", JSONObject().apply {
                            put("type", "string")
                        })
                        put("description", LlmPrompts.paramDescription("options"))
                    })
                    put("questions", JSONObject().apply {
                        put("type", "array")
                        put("description", LlmPrompts.paramDescription("questions"))
                        put("items", JSONObject().apply {
                            put("type", "object")
                            put("properties", JSONObject().apply {
                                put("header", JSONObject().apply {
                                    put("type", "string")
                                    put("description", LlmPrompts.paramDescription("question_header"))
                                })
                                put("question", JSONObject().apply {
                                    put("type", "string")
                                    put("description", LlmPrompts.paramDescription("question_text"))
                                })
                                put("multiSelect", JSONObject().apply {
                                    put("type", "boolean")
                                    put("description", LlmPrompts.paramDescription("question_multi_select"))
                                })
                                put("options", JSONObject().apply {
                                    put("type", "array")
                                    put("description", LlmPrompts.paramDescription("question_options"))
                                    put("items", JSONObject().apply {
                                        put("type", "object")
                                        put("properties", JSONObject().apply {
                                            put("label", JSONObject().apply {
                                                put("type", "string")
                                                put("description", LlmPrompts.paramDescription("option_label"))
                                            })
                                            put("description", JSONObject().apply {
                                                put("type", "string")
                                                put("description", LlmPrompts.paramDescription("option_description"))
                                            })
                                        })
                                        put("required", JSONArray().put("label"))
                                    })
                                })
                            })
                            put("required", JSONArray().apply {
                                put("header")
                                put("question")
                                put("options")
                            })
                        })
                    })
                    put("handoff_reason", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("handoff_reason"))
                    })
                    put("note", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("note"))
                    })
                    put("memory_action", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            put("list")
                            put("search")
                            put("add")
                            put("update")
                            put("delete")
                            put("enable")
                            put("disable")
                        })
                        put("description", LlmPrompts.paramDescription("memory_action"))
                    })
                    put("memory_id", JSONObject().apply {
                        put("type", "integer")
                        put("description", LlmPrompts.paramDescription("memory_id"))
                    })
                    put("memory_key", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("memory_key"))
                    })
                    put("memory_new_key", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("memory_new_key"))
                    })
                    put("memory_value", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("memory_value"))
                    })
                    put("memory_category", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("memory_category"))
                    })
                    put("memory_query", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("memory_query"))
                    })
                    put("memory_enabled", JSONObject().apply {
                        put("type", "boolean")
                        put("description", LlmPrompts.paramDescription("memory_enabled"))
                    })
                    put("remote_im_message", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("remote_im_message"))
                    })
                    put("remote_im_channel", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("remote_im_channel"))
                    })
                    put("notify_title", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("notify_title"))
                    })
                    put("notify_message", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("notify_message"))
                    })
                    put("notify_priority", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            put("normal")
                            put("high")
                        })
                        put("description", LlmPrompts.paramDescription("notify_priority"))
                    })
                    put("web_remote_action", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            put("enable")
                            put("disable")
                            put("enable_frp")
                            put("disable_frp")
                            put("status")
                        })
                        put("description", LlmPrompts.paramDescription("web_remote_action"))
                    })
                    put("proxy_action", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            put("status")
                            put("start")
                            put("stop")
                            put("pause")
                            put("resume")
                            put("reload")
                            put("enable_debug")
                            put("disable_debug")
                            put("get_logs")
                            put("clear_logs")
                            put("list_profiles")
                            put("select_group")
                            put("set_routing_mode")
                            put("test_delay")
                        })
                        put("description", LlmPrompts.paramDescription("proxy_action"))
                    })
                    put("proxy_log_lines", JSONObject().apply {
                        put("type", "integer")
                        put("description", LlmPrompts.paramDescription("proxy_log_lines"))
                    })
                    put("proxy_group", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("proxy_group"))
                    })
                    put("proxy_node", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("proxy_node"))
                    })
                    put("proxy_routing_mode", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            put("parallel")
                            put("chain_ovpn_over_proxy")
                            put("chain_proxy_over_ovpn")
                        })
                        put("description", LlmPrompts.paramDescription("proxy_routing_mode"))
                    })
                    put("routine_name", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("routine_name"))
                    })
                    put("routine_icon", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("routine_icon"))
                    })
                    put("routine_instruction", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("routine_instruction"))
                    })
                    put("schedule_type", JSONObject().apply {
                        put("type", "string")
                        put("enum", JSONArray().apply {
                            put("time")
                            put("interval")
                            put("geofence")
                        })
                        put("description", LlmPrompts.paramDescription("schedule_type"))
                    })
                    put("schedule_time", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("schedule_time"))
                    })
                    put("schedule_repeat", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("schedule_repeat"))
                    })
                    put("schedule_interval", JSONObject().apply {
                        put("type", "integer")
                        put("description", LlmPrompts.paramDescription("schedule_interval"))
                    })
                    put("schedule_location", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("schedule_location"))
                    })
                    put("schedule_on_enter", JSONObject().apply {
                        put("type", "boolean")
                        put("description", LlmPrompts.paramDescription("schedule_on_enter"))
                    })
                    put("suggested_routine_name", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("suggested_routine_name"))
                    })
                    put("suggested_routine_icon", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("suggested_routine_icon"))
                    })
                    put("command", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("command"))
                    })
                    put("timeout_seconds", JSONObject().apply {
                        put("type", "integer")
                        put("description", LlmPrompts.paramDescription("timeout_seconds"))
                    })
                    put("skill_name", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("skill_name"))
                    })
                    if (mode == Mode.MAIN) {
                        put("keyword", JSONObject().apply {
                            put("type", "string")
                            put("description", LlmPrompts.paramDescription("keyword"))
                        })
                        put("browser_action", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray().apply {
                                BrowserAction.allValues.forEach { put(it) }
                            })
                            put("description", LlmPrompts.paramDescription("browser_action"))
                        })
                        put("url", JSONObject().apply {
                            put("type", "string")
                            put("description", LlmPrompts.paramDescription("url"))
                        })
                        put("selector", JSONObject().apply {
                            put("type", "string")
                            put("description", LlmPrompts.paramDescription("selector"))
                        })
                        put("coordinate_x", JSONObject().apply {
                            put("type", "integer")
                            put("description", LlmPrompts.paramDescription("coordinate_x"))
                        })
                        put("coordinate_y", JSONObject().apply {
                            put("type", "integer")
                            put("description", LlmPrompts.paramDescription("coordinate_y"))
                        })
                        put("amount", JSONObject().apply {
                            put("type", "integer")
                            put("description", LlmPrompts.paramDescription("amount"))
                        })
                        put("script", JSONObject().apply {
                            put("type", "string")
                            put("description", LlmPrompts.paramDescription("script"))
                        })
                        put("user_agent", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray().apply {
                                put("desktop")
                                put("mobile")
                            })
                            put("description", LlmPrompts.paramDescription("user_agent"))
                        })
                        put("full_page", JSONObject().apply {
                            put("type", "boolean")
                            put("description", LlmPrompts.paramDescription("full_page"))
                        })
                        put("tab_id", JSONObject().apply {
                            put("type", "integer")
                            put("description", LlmPrompts.paramDescription("tab_id"))
                        })
                        put("viewport_width", JSONObject().apply {
                            put("type", "integer")
                            put("description", LlmPrompts.paramDescription("viewport_width"))
                        })
                        put("viewport_height", JSONObject().apply {
                            put("type", "integer")
                            put("description", LlmPrompts.paramDescription("viewport_height"))
                        })
                        put("reset", JSONObject().apply {
                            put("type", "boolean")
                            put("description", LlmPrompts.paramDescription("reset"))
                        })
                        put("search_engine", JSONObject().apply {
                            put("type", "string")
                            put("enum", JSONArray().apply {
                                put("baidu")
                                put("google")
                                put("bing")
                            })
                            put("description", LlmPrompts.paramDescription("search_engine"))
                        })
                        put("title", JSONObject().apply {
                            put("type", "string")
                            put("description", LlmPrompts.paramDescription("title"))
                        })
                    }
                    put("agent_name", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("agent_name"))
                    })
                    put("acp_server", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("acp_server"))
                    })
                    put("task", JSONObject().apply {
                        put("type", "string")
                        put("description", LlmPrompts.paramDescription("task"))
                    })
                })
                put("required", JSONArray().apply {
                    put("thought")
                    put("action_type")
                })
            })
            })
        }
    }

    fun toolsArray(mode: Mode = Mode.MAIN): JSONArray {
        return JSONArray().put(phoneActionTool(mode))
    }

    fun anthropicPhoneActionTool(mode: Mode = Mode.MAIN): JSONObject {
        return JSONObject().apply {
            put("name", "phone_action")
            put("description", if (mode == Mode.SUB_AGENT) {
                LlmPrompts.subAgentToolDescription()
            } else {
                LlmPrompts.toolDescription()
            })
            put("input_schema", phoneActionTool(mode).getJSONObject("function").getJSONObject("parameters"))
        }
    }

    fun anthropicToolsArray(mode: Mode = Mode.MAIN): JSONArray {
        return JSONArray().put(anthropicPhoneActionTool(mode))
    }
}
