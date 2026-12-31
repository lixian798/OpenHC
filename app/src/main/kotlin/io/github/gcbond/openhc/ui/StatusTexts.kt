package io.github.gcbond.openhc.ui

import android.content.Context
import io.github.gcbond.openhc.R
import io.github.gcbond.openhc.connection.ConnectionUiState
import io.github.gcbond.openhc.connection.EndCause
import io.github.gcbond.openhc.connection.Notice
import io.github.gcbond.openhc.connection.WiredEndReason
import io.github.gcbond.openhc.core.auth.AuthFailure
import io.github.gcbond.openhc.core.hisight.HiSightEndReason
import io.github.gcbond.openhc.core.session.EndReason

// 连接状态 → 界面文字。
//
// android4-support 分支：原来是 @Composable + stringResource，现在改成普通函数，接 Context 取字符串。
// 好处是这些映射可以脱离界面单独测试，也能在任何线程上调用。

internal fun noticeText(context: Context, notice: Notice): String = when (notice) {
    Notice.IdentityMissing -> context.getString(R.string.notice_identity_missing)
    is Notice.IdentityInvalid -> context.getString(R.string.notice_identity_invalid, notice.reason)
    Notice.VpnConsentRequired -> context.getString(R.string.notice_vpn_required)
    is Notice.VpnUnavailable -> context.getString(R.string.notice_vpn_unavailable, notice.reason)
    is Notice.TrustStoreCorrupt -> context.getString(R.string.notice_trust_corrupt, notice.reason)
    is Notice.TrustStoreUnavailable -> context.getString(R.string.notice_trust_unavailable, notice.reason)
    is Notice.StartFailed -> context.getString(R.string.notice_start_failed, notice.reason)
    is Notice.Ended -> context.getString(R.string.notice_ended, endCauseText(context, notice.cause))
}

private fun endCauseText(context: Context, cause: EndCause): String = when (cause) {
    EndCause.UserStop -> context.getString(R.string.end_user_stop)
    is EndCause.Wired -> {
        val text = context.getString(wiredEndText(cause.reason))
        cause.detail?.let { context.getString(R.string.end_with_detail, text, it) } ?: text
    }
    is EndCause.Session -> sessionEndText(context, cause.reason)
    is EndCause.Failure -> context.getString(R.string.end_failure, cause.message)
}

private fun wiredEndText(reason: WiredEndReason): Int = when (reason) {
    WiredEndReason.STOPPED -> R.string.end_user_stop
    WiredEndReason.BUSY -> R.string.end_wired_busy
    WiredEndReason.USB_HOST_UNSUPPORTED -> R.string.end_wired_usb_host_unsupported
    WiredEndReason.VPN_CONSENT_REQUIRED -> R.string.end_wired_vpn_consent
    WiredEndReason.VPN_UNAVAILABLE -> R.string.end_wired_vpn_unavailable
    WiredEndReason.VPN_FAILED -> R.string.end_wired_vpn_failed
    WiredEndReason.PHONE_NOT_FOUND -> R.string.end_wired_phone_not_found
    WiredEndReason.USB_PERMISSION_DENIED -> R.string.end_wired_usb_denied
    WiredEndReason.USB_PERMISSION_TIMEOUT -> R.string.end_wired_usb_timeout
    WiredEndReason.CAR_INFO_FAILED -> R.string.end_wired_car_info_failed
    WiredEndReason.PHONE_DID_NOT_SWITCH -> R.string.end_wired_phone_did_not_switch
    WiredEndReason.USB_NETWORK_UNUSABLE -> R.string.end_wired_usb_network_unusable
    WiredEndReason.PHONE_UNPLUGGED -> R.string.end_wired_phone_unplugged
    WiredEndReason.LINK_LOST -> R.string.end_wired_link_lost
    WiredEndReason.VPN_REVOKED -> R.string.end_wired_vpn_revoked
    WiredEndReason.TUNNEL_CLOSED -> R.string.end_wired_tunnel_closed
    WiredEndReason.ERROR -> R.string.end_wired_error
}

/** 常见原因给一句好懂的话；其余的用会话层自带的说明（已经是中文，不含密钥和设备标识）。 */
private fun sessionEndText(context: Context, reason: EndReason): String = when (reason) {
    EndReason.LocalStop -> context.getString(R.string.end_user_stop)
    EndReason.ControlHandshakeTimeout -> context.getString(R.string.end_session_handshake_timeout)
    is EndReason.AuthFailed -> when (reason.failure) {
        is AuthFailure.ConnectionClosed -> context.getString(R.string.end_session_auth_closed)
        AuthFailure.NotTrusted -> context.getString(R.string.end_session_not_trusted)
        else -> context.getString(R.string.end_session_auth_failed, reason.failure.toString())
    }
    is EndReason.KeepAliveTimeout -> context.getString(R.string.end_session_keepalive)
    is EndReason.ProjectionEnded -> when (reason.reason) {
        HiSightEndReason.LOCAL_SHUTDOWN -> context.getString(R.string.end_user_stop)
        HiSightEndReason.PEER_TEARDOWN -> context.getString(R.string.end_projection_teardown)
        HiSightEndReason.CONTROL_CLOSED -> context.getString(R.string.end_projection_control_closed)
        HiSightEndReason.VIDEO_CLOSED -> context.getString(R.string.end_projection_video_closed)
        HiSightEndReason.REMOTE_CONTROL_CLOSED -> context.getString(R.string.end_projection_remote_closed)
    }
    is EndReason.ProtocolError, is EndReason.PeerClosed, is EndReason.NetworkError,
    is EndReason.VideoSinkFailed, is EndReason.InternalError,
    -> reason.toString()
}

/**
 * 身份参数的状态由首页顶上的提示卡片按当前结果显示，状态卡里不再重复。
 * 首页用它过滤掉这两条提示，避免同一件事说两遍。
 */
internal fun io.github.gcbond.openhc.connection.ConnectionUiState.withoutIdentityNotice():
    io.github.gcbond.openhc.connection.ConnectionUiState =
    if (notice == io.github.gcbond.openhc.connection.Notice.IdentityMissing ||
        notice is io.github.gcbond.openhc.connection.Notice.IdentityInvalid
    ) {
        copy(notice = null)
    } else {
        this
    }
