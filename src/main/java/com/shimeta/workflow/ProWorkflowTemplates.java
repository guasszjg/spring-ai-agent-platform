package com.shimeta.workflow;

import java.util.List;

/**
 * 可以直接拿去商用的平台模板。每个模板：每条路都有回复，出错有兜底，
 * 用到的外部接口写成 {{env.名字}}，接口要返回什么写在 guide 里。
 */
final class ProWorkflowTemplates {

    private ProWorkflowTemplates() {
    }

    static final WorkflowTemplates.Builtin FOLLOWUP = new WorkflowTemplates.Builtin("followup", "多轮追问问答",
            "先把“它几点关门”这类追问补成完整问题，再查 FAQ 和知识库。适合客服、前台、售前咨询", "客服问答", "chat", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"rewrite","type":"REWRITE","config":{}},
             {"id":"faq","type":"FAQ","config":{"knowledgeBaseIds":[],"kbLabel":"知识库"}},
             {"id":"faqReply","type":"REPLY","config":{"from":"faq"}},
             {"id":"search","type":"RETRIEVE","config":{"knowledgeBaseIds":[],"kbLabel":"知识库"}},
             {"id":"answer","type":"LLM","config":{"prompt":"你是专业、耐心的客服。用一到三句话直接回答，先给结论再补充条件或例外。不确定的内容不要说，不要编造电话、价格和时间。","inheritAgentPrompt":false,"useHistory":true,"evidence":"search"}},
             {"id":"answerReply","type":"REPLY","config":{"from":"answer"}},
             {"id":"unknown","type":"REPLY","config":{"text":"这个问题我暂时没有查到准确答案。您可以换个说法再问，或回复“人工”联系客服。"}},
             {"id":"down","type":"REPLY","config":{"text":"服务暂时繁忙，请稍后再试。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"rewrite"},
             {"from":"rewrite","port":"next","to":"faq"},
             {"from":"faq","port":"hit","to":"faqReply"},
             {"from":"faq","port":"miss","to":"search"},
             {"from":"faq","port":"error","to":"search"},
             {"from":"search","port":"found","to":"answer"},
             {"from":"search","port":"empty","to":"unknown"},
             {"from":"search","port":"error","to":"down"},
             {"from":"answer","port":"next","to":"answerReply"},
             {"from":"answer","port":"error","to":"down"},
             {"from":"faqReply","port":"next","to":"end"},
             {"from":"answerReply","port":"next","to":"end"},
             {"from":"unknown","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,220],"rewrite":[240,220],"faq":[480,220],"faqReply":[740,60],"search":[740,280],
                      "answer":[1000,200],"answerReply":[1260,200],"unknown":[1000,380],"down":[1000,520],"end":[1520,260]}}
            """, List.of("知识库里准备好 FAQ 和资料文档", "智能体或调用方要带上对话历史，追问才能补全",
            "试运行连着问两句（如“前台在哪”“几点下班”）确认能接上"));

    static final WorkflowTemplates.Builtin SHOPS = new WorkflowTemplates.Builtin("shops", "门店与商户查询",
            "“有哪些火锅店”“某某店在几楼”这类问题按结构化名单直接回答，不调模型；名单里没有再查资料", "导购问路", "shop", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"rewrite","type":"REWRITE","config":{}},
             {"id":"list","type":"ENTITY","config":{"knowledgeBaseIds":[],"kbLabel":"商户知识库"}},
             {"id":"listReply","type":"REPLY","config":{"from":"list"}},
             {"id":"search","type":"RETRIEVE","config":{"knowledgeBaseIds":[],"kbLabel":"商户知识库"}},
             {"id":"answer","type":"LLM","config":{"prompt":"你是导购。只根据资料回答门店名称、位置、营业时间和经营内容。资料里没有这家店，就说没有查到，不要用相近的店代替。","inheritAgentPrompt":false,"useHistory":true,"evidence":"search"}},
             {"id":"answerReply","type":"REPLY","config":{"from":"answer"}},
             {"id":"none","type":"REPLY","config":{"text":"没有查到这家店的信息，您可以确认一下店名，或到服务台咨询。"}},
             {"id":"down","type":"REPLY","config":{"text":"服务暂时繁忙，请稍后再试。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"rewrite"},
             {"from":"rewrite","port":"next","to":"list"},
             {"from":"list","port":"hit","to":"listReply"},
             {"from":"list","port":"miss","to":"search"},
             {"from":"list","port":"error","to":"search"},
             {"from":"search","port":"found","to":"answer"},
             {"from":"search","port":"empty","to":"none"},
             {"from":"search","port":"error","to":"down"},
             {"from":"answer","port":"next","to":"answerReply"},
             {"from":"answer","port":"error","to":"down"},
             {"from":"listReply","port":"next","to":"end"},
             {"from":"answerReply","port":"next","to":"end"},
             {"from":"none","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,220],"rewrite":[240,220],"list":[480,220],"listReply":[740,60],"search":[740,280],
                      "answer":[1000,200],"answerReply":[1260,200],"none":[1000,380],"down":[1000,520],"end":[1520,260]}}
            """, List.of("商户资料按“【店名】分类：…；位置：…；营业时间：…；”的格式写，并在知识库里提取结构化条目",
            "英文名、简称写在“品牌英文名”“相关说法”字段里", "试运行问“有哪些××店”和“××店在哪”各一次"));

    static final WorkflowTemplates.Builtin REPAIR = new WorkflowTemplates.Builtin("repair", "售后报修工单",
            "用表单收集姓名、电话、设备和故障描述，提交到你们的工单系统并回复工单号；系统出错自动转人工", "售后服务", "ticket", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"form","type":"FORM","config":{"text":"为您登记报修，请提供以下信息：","fields":[
                {"name":"name","label":"姓名","kind":"text"},
                {"name":"phone","label":"电话","kind":"phone"},
                {"name":"device","label":"设备型号","kind":"text"},
                {"name":"problem","label":"故障描述","kind":"text"}]}},
             {"id":"create","type":"HTTP","config":{"method":"POST","url":"{{env.TICKET_API}}","timeout":15,"retry":1,
                "body":"{\\"name\\":\\"{{form.data.name}}\\",\\"phone\\":\\"{{form.data.phone}}\\",\\"device\\":\\"{{form.data.device}}\\",\\"problem\\":\\"{{form.data.problem}}\\",\\"source\\":\\"agentmatrix\\"}"}},
             {"id":"done","type":"REPLY","config":{"text":"报修已登记，工单号 {{create.data.id}}。工作人员会尽快通过 {{form.data.phone}} 联系您。"}},
             {"id":"cancelled","type":"REPLY","config":{"text":"好的，已取消报修。有需要随时找我。"}},
             {"id":"human","type":"HANDOFF","config":{"text":"系统暂时无法登记，已为您转人工客服，请稍候。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"form"},
             {"from":"form","port":"done","to":"create"},
             {"from":"form","port":"cancel","to":"cancelled"},
             {"from":"create","port":"ok","to":"done"},
             {"from":"create","port":"error","to":"human"},
             {"from":"done","port":"next","to":"end"},
             {"from":"cancelled","port":"next","to":"end"},
             {"from":"human","port":"next","to":"end"}],
            "layout":{"start":[0,200],"form":[240,200],"create":[500,120],"done":[760,60],"cancelled":[500,340],
                      "human":[760,220],"end":[1020,200]}}
            """, List.of("环境变量 TICKET_API 填工单系统地址：接收 POST JSON（name、phone、device、problem、source），返回 {\"id\":\"工单号\"}",
            "接口要鉴权时，在“create”节点加请求头，密钥放环境变量并标为密钥",
            "在“human”节点填值班群机器人地址，转人工时通知同事"));

    static final WorkflowTemplates.Builtin ORDER = new WorkflowTemplates.Builtin("order", "订单状态查询",
            "从用户话里取出订单号，调你们的订单接口，再让模型用一两句话说清状态和预计时间", "售后服务", "bolt", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"no","type":"EXTRACT","config":{"fields":[{"name":"order","kind":"custom","description":"订单号，一串字母和数字，没有就回 none"}]}},
             {"id":"query","type":"HTTP","config":{"method":"GET","url":"{{env.ORDER_API}}?order={{no.data.order}}","timeout":10,"retry":1}},
             {"id":"answer","type":"LLM","config":{"prompt":"下面是订单系统返回的信息。用一两句话告诉用户订单状态和预计时间，不要编造信息里没有的内容：\\n{{query.text}}","inheritAgentPrompt":false,"useHistory":false,"evidence":""}},
             {"id":"answerReply","type":"REPLY","config":{"from":"answer"}},
             {"id":"ask","type":"REPLY","config":{"text":"请告诉我订单号，我帮您查询。"}},
             {"id":"notFound","type":"REPLY","config":{"text":"没有查到这个订单，请核对订单号后再试，或回复“人工”联系客服。"}},
             {"id":"down","type":"REPLY","config":{"text":"订单服务暂时繁忙，请稍后再试。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"no"},
             {"from":"no","port":"found","to":"query"},
             {"from":"no","port":"missing","to":"ask"},
             {"from":"no","port":"error","to":"down"},
             {"from":"query","port":"ok","to":"answer"},
             {"from":"query","port":"error","to":"notFound"},
             {"from":"answer","port":"next","to":"answerReply"},
             {"from":"answer","port":"error","to":"down"},
             {"from":"answerReply","port":"next","to":"end"},
             {"from":"ask","port":"next","to":"end"},
             {"from":"notFound","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,220],"no":[240,220],"query":[500,120],"answer":[760,60],"answerReply":[1020,60],
                      "ask":[500,340],"notFound":[760,220],"down":[760,400],"end":[1280,220]}}
            """, List.of("环境变量 ORDER_API 填订单查询地址：GET ?order=订单号，返回订单 JSON（如 status、eta）；查不到返回 404",
            "订单号格式特别时，改“no”节点的说明，例如“以 SO 开头的 12 位编号”"));

    static final WorkflowTemplates.Builtin LOGISTICS = new WorkflowTemplates.Builtin("logistics", "批量物流查询",
            "用手机号查出名下订单，逐个查物流（同时查，最多 10 单），汇总成一段话回复", "售后服务", "route", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"phone","type":"EXTRACT","config":{"fields":[{"name":"phone","kind":"phone"}]}},
             {"id":"orders","type":"HTTP","config":{"method":"GET","url":"{{env.ORDER_API}}?phone={{phone.data.phone}}","timeout":10,"retry":1}},
             {"id":"track","type":"LOOP","config":{"list":{"from":"orders","field":"data.items"},"action":"http","method":"GET",
                "url":"{{env.LOGISTICS_API}}?no={{item.no}}","headers":[],"args":{},"max":10,"parallel":true}},
             {"id":"sum","type":"LLM","config":{"prompt":"下面是用户几笔订单的物流信息，每行一单。逐单用一句话说明：订单号、当前状态、最新位置或预计送达时间。不要编造：\\n{{track.text}}","inheritAgentPrompt":false,"useHistory":false,"evidence":""}},
             {"id":"sumReply","type":"REPLY","config":{"from":"sum"}},
             {"id":"ask","type":"REPLY","config":{"text":"请提供下单时用的手机号，我帮您查物流。"}},
             {"id":"partial","type":"REPLY","config":{"text":"有的订单物流暂时查不到，请稍后再试，或回复“人工”联系客服。"}},
             {"id":"down","type":"REPLY","config":{"text":"查询服务暂时繁忙，请稍后再试。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"phone"},
             {"from":"phone","port":"found","to":"orders"},
             {"from":"phone","port":"missing","to":"ask"},
             {"from":"phone","port":"error","to":"down"},
             {"from":"orders","port":"ok","to":"track"},
             {"from":"orders","port":"error","to":"down"},
             {"from":"track","port":"ok","to":"sum"},
             {"from":"track","port":"error","to":"partial"},
             {"from":"sum","port":"next","to":"sumReply"},
             {"from":"sum","port":"error","to":"down"},
             {"from":"sumReply","port":"next","to":"end"},
             {"from":"ask","port":"next","to":"end"},
             {"from":"partial","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,240],"phone":[240,240],"orders":[480,140],"track":[720,80],"sum":[960,40],
                      "sumReply":[1200,40],"ask":[480,380],"partial":[960,220],"down":[720,400],"end":[1460,240]}}
            """, List.of("环境变量 ORDER_API：GET ?phone=手机号，返回 {\"items\":[{\"no\":\"订单号\"}]}",
            "环境变量 LOGISTICS_API：GET ?no=订单号，返回该单物流 JSON",
            "手机号是个人信息：这个流程建议只放在登录后的渠道或开放接口里用"));

    static final WorkflowTemplates.Builtin FEEDBACK = new WorkflowTemplates.Builtin("feedback", "满意度回访",
            "先问满意度；一般或不满意时收集问题和电话，转给客服跟进", "会员营销", "gift", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"rate","type":"OPTIONS","config":{"text":"感谢您的使用！请问这次服务您满意吗？","options":[
                {"port":"good","label":"满意"},{"port":"fair","label":"一般"},{"port":"bad","label":"不满意"}]}},
             {"id":"thanks","type":"REPLY","config":{"text":"谢谢您的认可，祝您生活愉快！"}},
             {"id":"detail","type":"FORM","config":{"text":"很抱歉没让您满意。请告诉我们哪里可以做得更好：","fields":[
                {"name":"issue","label":"问题","kind":"text"},
                {"name":"phone","label":"联系电话","kind":"phone"}]}},
             {"id":"notify","type":"HANDOFF","config":{"text":"已收到您的意见，客服会在 24 小时内联系您。"}},
             {"id":"bye","type":"REPLY","config":{"text":"好的，感谢您的反馈。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"rate"},
             {"from":"rate","port":"good","to":"thanks"},
             {"from":"rate","port":"fair","to":"detail"},
             {"from":"rate","port":"bad","to":"detail"},
             {"from":"detail","port":"done","to":"notify"},
             {"from":"detail","port":"cancel","to":"bye"},
             {"from":"thanks","port":"next","to":"end"},
             {"from":"notify","port":"next","to":"end"},
             {"from":"bye","port":"next","to":"end"}],
            "layout":{"start":[0,200],"rate":[240,200],"thanks":[500,60],"detail":[500,280],"notify":[760,220],
                      "bye":[760,380],"end":[1020,200]}}
            """, List.of("在“notify”节点填值班群机器人地址，收到差评时通知同事",
            "可以在「任务」页配批量运行，给一批用户发回访"));

    static final WorkflowTemplates.Builtin EXPERTS = new WorkflowTemplates.Builtin("experts", "专家分诊",
            "先判断问题属于技术还是售后，分别交给对应的专业智能体回答；其他问题查 FAQ", "智能体协作", "bot", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"intent","type":"CLASSIFY","config":{"intents":[
                {"port":"tech","description":"设备故障、参数规格、使用方法、软件安装和升级"},
                {"port":"service","description":"保修、退换货、维修进度、发票、投诉"}]}},
             {"id":"techAgent","type":"AGENT","config":{"agentId":"","agentLabel":"技术支持智能体","message":"","fallback":""}},
             {"id":"techReply","type":"REPLY","config":{"from":"techAgent"}},
             {"id":"serviceAgent","type":"AGENT","config":{"agentId":"","agentLabel":"售后服务智能体","message":"","fallback":""}},
             {"id":"serviceReply","type":"REPLY","config":{"from":"serviceAgent"}},
             {"id":"faq","type":"FAQ","config":{"knowledgeBaseIds":[],"kbLabel":"通用知识库"}},
             {"id":"faqReply","type":"REPLY","config":{"from":"faq"}},
             {"id":"unknown","type":"REPLY","config":{"text":"您的问题我记下了。可以说得具体一点，比如设备型号或订单号，或回复“人工”联系客服。"}},
             {"id":"down","type":"REPLY","config":{"text":"服务暂时繁忙，请稍后再试。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"intent"},
             {"from":"intent","port":"tech","to":"techAgent"},
             {"from":"intent","port":"service","to":"serviceAgent"},
             {"from":"intent","port":"unknown","to":"faq"},
             {"from":"intent","port":"error","to":"faq"},
             {"from":"techAgent","port":"ok","to":"techReply"},
             {"from":"techAgent","port":"error","to":"down"},
             {"from":"serviceAgent","port":"ok","to":"serviceReply"},
             {"from":"serviceAgent","port":"error","to":"down"},
             {"from":"faq","port":"hit","to":"faqReply"},
             {"from":"faq","port":"miss","to":"unknown"},
             {"from":"faq","port":"error","to":"unknown"},
             {"from":"techReply","port":"next","to":"end"},
             {"from":"serviceReply","port":"next","to":"end"},
             {"from":"faqReply","port":"next","to":"end"},
             {"from":"unknown","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,280],"intent":[240,280],"techAgent":[500,40],"techReply":[760,40],
                      "serviceAgent":[500,200],"serviceReply":[760,200],"faq":[500,380],"faqReply":[760,360],
                      "unknown":[760,500],"down":[1020,140],"end":[1280,280]}}
            """, List.of("先建好两个智能体：技术支持（绑产品手册）和售后服务（绑售后政策），各自调试好再选进来",
            "意图说明可以按你们的业务改，越具体分得越准"));

    static final WorkflowTemplates.Builtin HUB = new WorkflowTemplates.Builtin("hub", "多业务总入口",
            "一个入口给用户选业务，每个业务交给一个已上线的子流程处理。业务多时便于分开维护", "通用", "branch", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"menu","type":"OPTIONS","config":{"text":"您好，请选择要办理的业务：","options":[
                {"port":"first","label":"业务咨询"},{"port":"second","label":"售后服务"}]}},
             {"id":"flowA","type":"SUBFLOW","config":{"workflowId":"","workflowLabel":"业务咨询流程","message":"","args":{}}},
             {"id":"replyA","type":"REPLY","config":{"from":"flowA"}},
             {"id":"flowB","type":"SUBFLOW","config":{"workflowId":"","workflowLabel":"售后服务流程","message":"","args":{}}},
             {"id":"replyB","type":"REPLY","config":{"from":"flowB"}},
             {"id":"down","type":"REPLY","config":{"text":"该业务暂时无法办理，请稍后再试或联系客服。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"menu"},
             {"from":"menu","port":"first","to":"flowA"},
             {"from":"menu","port":"second","to":"flowB"},
             {"from":"flowA","port":"ok","to":"replyA"},
             {"from":"flowA","port":"error","to":"down"},
             {"from":"flowB","port":"ok","to":"replyB"},
             {"from":"flowB","port":"error","to":"down"},
             {"from":"replyA","port":"next","to":"end"},
             {"from":"replyB","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,200],"menu":[240,200],"flowA":[500,80],"replyA":[760,80],"flowB":[500,320],
                      "replyB":[760,320],"down":[760,200],"end":[1020,200]}}
            """, List.of("先把每个业务各做成一个工作流并上线，子流程里不能有“选项”“表单”节点",
            "业务多于两个时，在“menu”里加选项，再复制一组子流程和回复"));

    static final WorkflowTemplates.Builtin DAILY = new WorkflowTemplates.Builtin("daily", "每日活动播报",
            "从知识库整理今天的活动，写成一段播报。配合「任务」页的定时触发，每天自动推到群里", "自动任务", "bolt", """
            {"schemaVersion":1,"nodes":[
             {"id":"start","type":"START","config":{"inputs":[]}},
             {"id":"news","type":"RETRIEVE","config":{"knowledgeBaseIds":[],"kbLabel":"活动知识库"}},
             {"id":"write","type":"LLM","config":{"prompt":"把资料整理成一段今日活动播报：第一句问候，然后分点列出活动名称、时间、地点和亮点，最多 5 条，每条一行。只写资料里有的活动，不要编造。","inheritAgentPrompt":false,"useHistory":false,"evidence":"news"}},
             {"id":"writeReply","type":"REPLY","config":{"from":"write"}},
             {"id":"none","type":"REPLY","config":{"text":"今天暂时没有新的活动信息。"}},
             {"id":"down","type":"REPLY","config":{"text":"今天的播报生成失败，请检查知识库和模型设置。"}},
             {"id":"end","type":"END","config":{}}],
            "edges":[
             {"from":"start","port":"next","to":"news"},
             {"from":"news","port":"found","to":"write"},
             {"from":"news","port":"empty","to":"none"},
             {"from":"news","port":"error","to":"down"},
             {"from":"write","port":"next","to":"writeReply"},
             {"from":"write","port":"error","to":"down"},
             {"from":"writeReply","port":"next","to":"end"},
             {"from":"none","port":"next","to":"end"},
             {"from":"down","port":"next","to":"end"}],
            "layout":{"start":[0,180],"news":[240,180],"write":[500,100],"writeReply":[760,100],"none":[500,260],
                      "down":[760,260],"end":[1020,180]}}
            """, List.of("上线后到「任务」页加一个定时，发给工作流的话写“今天有哪些活动”",
            "定时里填飞书、钉钉或企业微信的群机器人地址，播报会自动推送",
            "活动资料要写清日期，过期活动及时下线"));
}
