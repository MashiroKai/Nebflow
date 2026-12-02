package nebflow.core.browser

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import scala.util.Try

/*
 * BU P1 · login-rules 接 daemon（权威依据：vault 审计文档主线二 P1「会话健康探针：任务起跑
 * 先探页面状态（守卫/有密码框/有验证码，读数已有）；判定需登录即转人在环登录（login.mjs
 * 已有），登录回执后放行任务」）。
 *
 * 判据体系与 seed lib.mjs 同形同优先序：显式旗标 > <browser-use home>/config/login-rules.json
 * 按主机正则匹配 > 内置弱启发式（state==OK）。规则文件与种子脚本共享同一份；装载 fail-open
 * 到空（缺文件/坏 JSON/坏正则条目丢弃），与 seed catch→[] 同口径。纯层无 IO 可单测；
 * 不读真实密钥、不自动填凭据——登录始终由人在可见 Chrome 窗口完成。
 */
object BrowserLoginRules:

  final case class LoginRule(
    name: Option[String],
    hostPattern: String,
    successUrl: Option[String],
    successSelector: Option[String]
  )

  final case class Criteria(
    source: String,
    successUrl: Option[scala.util.matching.Regex],
    successSelector: Option[String]
  )

  /** 判据求值读数：真实 URL（不脱敏——正则判据要看全 URL）＋页面状态＋selector 在场读数。 */
  final case class LoginProbe(url: String, state: String, selectorPresent: Option[Boolean])

  /** 装载 <configDir>/login-rules.json：缺文件/坏 JSON → 空；坏 hostPattern 条目丢弃（seed 同口径）。 */
  def loadRules(configDir: Path): List[LoginRule] =
    val f = configDir.resolve("login-rules.json")
    if !Files.isRegularFile(f) then Nil
    else
      val text = Try(Files.readString(f, StandardCharsets.UTF_8)).toOption
      val parsed = text.flatMap(t => io.circe.parser.parse(t).toOption)
      parsed match
        case None => Nil
        case Some(json) =>
          json.hcursor
            .downField("rules")
            .values
            .getOrElse(Vector.empty)
            .toList
            .flatMap(decodeRule)

  private def decodeRule(j: io.circe.Json): Option[LoginRule] =
    val c = j.hcursor
    for
      host <- c.get[String]("hostPattern").toOption
      _ <- scala.util.Try(new scala.util.matching.Regex(host)).toOption // 坏正则条目丢弃
    yield LoginRule(
      name = c.get[String]("name").toOption,
      hostPattern = host,
      successUrl = c.get[String]("successUrl").toOption,
      successSelector = c.get[String]("successSelector").toOption
    )

  /** 按主机匹配：host 对 hostPattern 正则，第一条命中即用（seed 同序）；坏 URL → None。 */
  def matchRule(url: String, rules: List[LoginRule]): Option[LoginRule] =
    for
      uri <- scala.util.Try(java.net.URI.create(url)).toOption
      host <- Option(uri.getHost)
      rule <- rules.find(r => scala.util.Try(r.hostPattern.r.findFirstIn(host).isDefined).getOrElse(false))
    yield rule

  /**
   * 判据合成（优先序 seed 同）：显式旗标 > 按站规则 > 启发式；
   * 显式 success_url 非法正则 → Left（显式报错，不静默降级）。
   */
  def criteriaFor(
    url: String,
    successUrl: Option[String],
    successSelector: Option[String],
    rules: List[LoginRule]
  ): Either[String, Criteria] =
    if successUrl.isDefined || successSelector.isDefined then
      successUrl match
        case Some(re) =>
          scala.util
            .Try(new scala.util.matching.Regex(re))
            .toEither
            .map(r => Criteria("explicit", Some(r), successSelector))
            .left
            .map(_ => s"success_url 不是合法正则：$re")
        case None => Right(Criteria("explicit", None, successSelector))
    else
      matchRule(url, rules) match
        case Some(rule) =>
          val compiled = rule.successUrl.flatMap(re => scala.util.Try(new scala.util.matching.Regex(re)).toOption)
          Right(Criteria("login-rules.json:" + rule.name.getOrElse(rule.hostPattern), compiled, rule.successSelector))
        case None => Right(Criteria("heuristic", None, None))

  /**
   * 判据求值：url 正则命中即成；否则 selector 在场读数即成；都未设 → 启发式 state==OK
   * （ANTIBOT / CAPTCHA / LOGIN 天然非 OK，反爬拦截不放行）。
   */
  def met(criteria: Criteria, probe: LoginProbe): Boolean =
    val urlHit = criteria.successUrl.exists(re => re.findFirstIn(probe.url).isDefined)
    if urlHit then true
    else
      criteria.successSelector match
        case Some(_) => probe.selectorPresent.getOrElse(false)
        case None => probe.state == "OK"

end BrowserLoginRules
