package nebflow.gateway

import nebflow.shared.TunnelOriginMark
import org.http4s.Request

/** The session subject comes only from a validated ViaSession credential, never a client frame. */
private[gateway] object BrowserTakeoverAuth:

  /**
   * Single origin-gate entry point for browser takeover / watch / CU routes and frames.
   *
   * Requests arriving over the portal tunnel (`PortalTunnelBridge`) carry the process-self-signed
   * [[TunnelOriginMark]] header (injected after dropping client-supplied `Origin` and any forged
   * mark header). Direct requests must satisfy [[validOrigin]] against the request's `Origin` /
   * `Host` headers and `allowed` whitelist.
   */
  def validRequestOrigin(req: Request[?], allowed: Set[String] = HealthRoutes.allowedProbeOrigins): Boolean =
    TunnelOriginMark.isMarked(req) || {
      val origin = req.headers.headers.find(_.name.toString.equalsIgnoreCase("Origin")).map(_.value)
      val host = req.headers.headers.find(_.name.toString.equalsIgnoreCase("Host")).map(_.value).getOrElse("")
      validOrigin(origin, host, allowed)
    }

  def validOrigin(origin: Option[String], expectedAuthority: String, allowed: Set[String]): Boolean =
    origin.exists { value =>
      try
        val uri = new java.net.URI(value)
        val scheme = Option(uri.getScheme).getOrElse("").toLowerCase
        val valid = (scheme == "http" || scheme == "https") && uri.getHost != null &&
          uri.getUserInfo == null && (uri.getRawPath == null || uri.getRawPath.isEmpty) &&
          uri.getRawQuery == null && uri.getRawFragment == null
        val canonical = HealthRoutes.canonicalOrigin(value)
        valid && canonical.exists(o =>
          allowed.contains(o) || HealthRoutes.canonicalOrigin(s"$scheme://$expectedAuthority").contains(o)
        )
      catch case _: Exception => false
    }

  def allowed(sessionSubject: Option[String], ownerSubject: Option[String]): Boolean =
    (sessionSubject, ownerSubject) match
      case (Some(session), Some(owner)) => session.nonEmpty && owner.nonEmpty && session == owner
      case _ => false
