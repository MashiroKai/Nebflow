package nebflow.core

import io.circe.Json
import munit.FunSuite

/**
 * 聊天记录检索全历史覆盖回归与负控（chat-history-search 批）。
 *
 * 验证面：
 *   1. 压缩前早期消息（compaction/<ts>-before.json）与历史 Pop/Card 文件卡片可检索；
 *   2. 跨主会话、Bot 桥接会话（bridges）、画布问答（ask-*）全覆盖，后台节点（delegate-/node-）与 team 子代理严格排除；
 *   3. 无关键词浏览流（q=""）支持 message 与 file 分页；
 *   4. 单会话增量 upsertSession 后立即可查；
 *   5. 负控：stand recall 仍保持主会话口径不串画布问答；无压缩快照时早期历史不可见。
 */
class ChatSearchHistorySpec extends FunSuite:

  private val MainId = "main-chat-0001"
  private val BridgeId = "bridge-weixin-0002"
  private val AskId = "ask-a1b2c3d4"
  private val NodeId = "node-worker-0003"
  private val DelegateId = "delegate-worker-0004"

  private val T0 = 1764568800000L

  private def seedRoot(root: os.Path): Unit =
    val sessions = root / "sessions"
    os.makeDir.all(sessions)

    // 1. 主会话：实时转录只有最新 1 条，早期消息与 Pop 文件卡片在 compaction/*-before.json
    os.write(
      sessions / s"$MainId.json",
      """[{"role":"user","content":"今天最新消息：状态正常","timestamp":""" + (T0 + 100000L) + """}]"""
    )
    val comp = sessions / MainId / "compaction"
    os.makeDir.all(comp)
    os.write(
      comp / "20251130T000000-before.json",
      "[" +
        s"""{"role":"user","content":"压缩前老记录：第一壁材料热流密度报告","timestamp":$T0},""" +
        s"""{"role":"assistant","content":[{"type":"text","text":"已生成文件"},{"type":"tool_use","id":"t1","name":"Pop","input":{"filePath":"D:/docs/legacy-design.pdf","title":"历史设计稿.pdf"}}],"timestamp":${T0 + 1000L}}""" +
        "]"
    )

    // 2. Bot 桥接会话（带 bridges 字段）
    os.write(
      sessions / s"$BridgeId.json",
      s"""[{"role":"user","content":"微信桥接消息：周末开会纪要","timestamp":${T0 + 2000L}}]"""
    )

    // 3. 画布问答会话（ask-*，不在 _index.json）
    os.write(
      sessions / s"$AskId.json",
      s"""[{"role":"user","content":"画布问答：这段代码为什么慢","timestamp":${T0 + 3000L}}]"""
    )

    // 4. 后台节点 / 派发会话（必须被排除）
    os.write(
      sessions / s"$NodeId.json",
      s"""[{"role":"user","content":"节点内部日志：绝对不能出现在聊天检索里","timestamp":${T0 + 4000L}}]"""
    )
    os.write(
      sessions / s"$DelegateId.json",
      s"""[{"role":"user","content":"派发子任务：绝对不能出现在聊天检索里","timestamp":${T0 + 5000L}}]"""
    )

    val indexJson =
      s"""{
         |  "activeId": "$MainId",
         |  "sessions": [
         |    {"id":"$MainId","name":"主会话","agentName":"Nebula","createdAt":$T0,"updatedAt":${T0 + 100000L}},
         |    {"id":"$BridgeId","name":"微信桥接","bridges":{"weixin-ilink":{"peer":"owner"}},"createdAt":$T0,"updatedAt":${T0 + 2000L}},
         |    {"id":"$NodeId","name":"后台节点","createdAt":$T0,"updatedAt":${T0 + 4000L}},
         |    {"id":"$DelegateId","name":"派发任务","createdAt":$T0,"updatedAt":${T0 + 5000L}}
         |  ],
         |  "folders": []
         |}""".stripMargin
    os.write(sessions / "_index.json", indexJson)

  private def withTempRoot(test: os.Path => Unit): Unit =
    val tmp = os.temp.dir(prefix = "nb-chat-search-hist-")
    try
      seedRoot(tmp)
      test(tmp)
    finally os.remove.all(tmp)

  test("全历史覆盖：压缩前早期消息 + 历史 Pop 文件卡片 + 跨主/桥接/画布问答可查，后台节点排除") {
    withTempRoot { root =>
      RecallEngine.update(root, source = "test")

      // 1. 压缩前早期消息可查
      val rOld = RecallEngine.queryChatSearch(root, q = "热流密度", kinds = List("message")).toOption.get
      assertEquals(rOld.hits.map(_.sid), List(MainId))
      assertEquals(rOld.hits.head.ts, T0)

      // 2. 压缩前历史 Pop 文件卡片在 file 标签可查（包含无关键词浏览流）
      val rFilesBrowse = RecallEngine.queryChatSearch(root, q = "", kinds = List("file")).toOption.get
      assert(
        rFilesBrowse.hits.exists(_.snippet.contains("历史设计稿.pdf")),
        s"expected legacy Pop file, got ${rFilesBrowse.hits}"
      )
      val rFilesSearch = RecallEngine.queryChatSearch(root, q = "legacy-design", kinds = List("file")).toOption.get
      assertEquals(rFilesSearch.hits.length, 1)

      // 3. Bot 桥接与画布问答可查
      val rBridge = RecallEngine.queryChatSearch(root, q = "开会纪要", kinds = List("message")).toOption.get
      assertEquals(rBridge.hits.map(_.sid), List(BridgeId))

      val rAsk = RecallEngine.queryChatSearch(root, q = "这段代码为什么慢", kinds = List("message")).toOption.get
      assertEquals(rAsk.hits.map(_.sid), List(AskId))

      // 4. 无关键词全部会话浏览流按时间倒序覆盖跨会话
      val rAllBrowse = RecallEngine.queryChatSearch(root, q = "", kinds = List("message"), limit = 10).toOption.get
      assert(rAllBrowse.hits.map(_.sid).toSet == Set(MainId, BridgeId, AskId))
      assert(!rAllBrowse.hits.exists(h => h.sid == NodeId || h.sid == DelegateId))

      // 5. 负控：后台节点与派发会话绝不入结果
      val rNode = RecallEngine.queryChatSearch(root, q = "绝对不能出现", kinds = List("message")).toOption.get
      assertEquals(rNode.hits, Nil)

      // 6. 负控：stand recall 原生检索不串画布问答
      val recallHits = RecallEngine.search(root, "这段代码为什么慢")
      assertEquals(recallHits, Nil)
    }
  }

  test("单会话增量 upsertSession：新消息与压缩文件立即可检索") {
    withTempRoot { root =>
      RecallEngine.update(root, source = "test")
      val newTs = T0 + 200000L
      os.write.over(
        root / "sessions" / s"$MainId.json",
        s"""[{"role":"user","content":"今天最新消息：状态正常","timestamp":${T0 + 100000L}},{"role":"user","content":"刚刚落盘的新消息关键词：超导磁体","timestamp":$newTs}]"""
      )
      RecallEngine.upsertSession(root, MainId)
      val r = RecallEngine.queryChatSearch(root, q = "超导磁体", kinds = List("message")).toOption.get
      assertEquals(r.hits.length, 1)
      assertEquals(r.hits.head.ts, newTs)
    }
  }

  test("定向突变负控：拿掉压缩快照目录后，早期消息与历史文件均不可查") {
    withTempRoot { root =>
      os.remove.all(root / "sessions" / MainId / "compaction")
      RecallEngine.update(root, source = "test")
      val rOld = RecallEngine.queryChatSearch(root, q = "热流密度", kinds = List("message")).toOption.get
      assertEquals(rOld.hits, Nil)
      val rFiles = RecallEngine.queryChatSearch(root, q = "", kinds = List("file")).toOption.get
      assertEquals(rFiles.hits, Nil)
    }
  }

  test("Bot 与临时会话严格按 sid 隔离检索（关键词/图片/文件/链接/日期），且不串入 stand recall") {
    withTempRoot { root =>
      val sessions = root / "sessions"
      val botA = "bot-sess-alpha"
      val botB = "bot-sess-beta"
      val tempC = "temp-uuid-gamma"
      val tsDay1 = T0 + 10000L
      val tsDay2 = T0 + 86400000L + 10000L

      os.write(
        sessions / s"$botA.json",
        s"""[{"role":"user","content":"Alpha专属文本 https://alpha.example.com/a","timestamp":$tsDay1}]"""
      )
      os.write(
        sessions / s"$botB.json",
        "[" +
          s"""{"role":"user","content":"Beta专属暗号Day1 https://beta.example.com/doc [用户附加文件: /tmp/beta-spec.pdf]","timestamp":$tsDay1},""" +
          s"""{"role":"assistant","content":[{"type":"text","text":"Beta助手回复Day2"},{"type":"tool_use","id":"pb1","name":"Pop","input":{"filePath":"/tmp/beta-chart.png","kind":"image","title":"beta-chart.png"}}],"timestamp":$tsDay2}""" +
          "]"
      )
      os.write(
        sessions / s"$tempC.json",
        s"""[{"role":"user","content":"Temp专属暗号 https://temp.example.com/tool [用户附加图片: /tmp/temp-shot.jpg]","timestamp":$tsDay2}]"""
      )

      val idxJson =
        s"""{
           |  "activeId": "$MainId",
           |  "sessions": [
           |    {"id":"$MainId","name":"主会话","agentName":"Nebula","createdAt":$T0,"updatedAt":${T0 + 100000L}},
           |    {"id":"$botA","name":"Bot Alpha","agentName":"BotAlpha","sessionKind":"bot","createdAt":$T0,"updatedAt":$tsDay1},
           |    {"id":"$botB","name":"PsCube","agentName":"PsCube","sessionKind":"bot","createdAt":$T0,"updatedAt":$tsDay2},
           |    {"id":"$tempC","name":"可用工具介绍","sessionKind":"temp","createdAt":$T0,"updatedAt":$tsDay2}
           |  ],
           |  "folders": []
           |}""".stripMargin
      os.write.over(sessions / "_index.json", idxJson)

      RecallEngine.update(root, source = "test")

      // Bot B 按 sid 隔离检索：全部/关键词/图片/文件/链接/日期
      val bAll = RecallEngine.queryChatSearch(root, q = "", kinds = List("message"), sid = Some(botB)).toOption.get
      assertEquals(bAll.hits.map(_.sid).toSet, Set(botB))
      assertEquals(bAll.total, 2)

      val bKw =
        RecallEngine.queryChatSearch(root, q = "Alpha专属", kinds = List("message"), sid = Some(botB)).toOption.get
      assertEquals(bKw.hits, Nil)

      val bMedia = RecallEngine.queryChatSearch(root, q = "", kinds = List("media"), sid = Some(botB)).toOption.get
      assertEquals(bMedia.hits.map(_.sid), List(botB))
      assert(bMedia.hits.exists(_.snippet.contains("beta-chart.png")))

      val bFiles = RecallEngine.queryChatSearch(root, q = "", kinds = List("file"), sid = Some(botB)).toOption.get
      assertEquals(bFiles.hits.map(_.sid), List(botB))
      assert(bFiles.hits.exists(_.snippet.contains("beta-spec.pdf")))

      val bLinks = RecallEngine.queryChatSearch(root, q = "", kinds = List("link"), sid = Some(botB)).toOption.get
      assertEquals(bLinks.hits.map(_.sid), List(botB))
      assert(bLinks.hits.exists(_.snippet.contains("https://beta.example.com/doc")))

      val bDay1 = RecallEngine
        .queryChatSearch(root, q = "", kinds = List("message"), sid = Some(botB), until = Some(tsDay1))
        .toOption
        .get
      assertEquals(bDay1.hits.length, 1)
      assertEquals(bDay1.hits.head.ts, tsDay1)

      // Temp C 按 sid 隔离检索
      val cAll = RecallEngine.queryChatSearch(root, q = "", kinds = List("message"), sid = Some(tempC)).toOption.get
      assertEquals(cAll.hits.map(_.sid), List(tempC))
      val cMedia = RecallEngine.queryChatSearch(root, q = "", kinds = List("media"), sid = Some(tempC)).toOption.get
      assertEquals(cMedia.hits.map(_.sid), List(tempC))
      val cLinks = RecallEngine.queryChatSearch(root, q = "", kinds = List("link"), sid = Some(tempC)).toOption.get
      assert(cLinks.hits.exists(_.snippet.contains("https://temp.example.com/tool")))

      // stand recall 原生检索不串 Bot / Temp
      assertEquals(RecallEngine.search(root, "Beta专属暗号Day1"), Nil)
      assertEquals(RecallEngine.search(root, "Temp专属暗号"), Nil)

      // 按需增量同步：新消息落盘后直接 queryChatSearch(sid) 即可命中
      val tsNew = tsDay2 + 5000L
      os.write.over(
        sessions / s"$tempC.json",
        s"""[{"role":"user","content":"Temp专属暗号 https://temp.example.com/tool [用户附加图片: /tmp/temp-shot.jpg]","timestamp":$tsDay2},{"role":"assistant","content":"实时新增Temp回复","timestamp":$tsNew}]"""
      )
      val cLive =
        RecallEngine.queryChatSearch(root, q = "实时新增Temp回复", kinds = List("message"), sid = Some(tempC)).toOption.get
      assertEquals(cLive.hits.length, 1)
      assertEquals(cLive.hits.head.sid, tempC)
    }
  }

end ChatSearchHistorySpec
