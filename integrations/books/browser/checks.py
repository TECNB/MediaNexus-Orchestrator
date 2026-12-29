import time
from urllib.parse import urlsplit


REASONS = {
    'NAVIGATION': '来源页面未能打开，请检查网络或站点响应。',
    'NO_RESPONSE': '页面导航未返回响应。',
    'HTTP_REJECTED': '来源未返回成功响应。',
    'ORIGIN_REJECTED': '页面离开了允许的站点，已停止。',
    'CHALLENGE': '来源要求人机验证，请通过 SSH 转发 noVNC 完成验证后重试。',
    'LOGIN_REQUIRED': '来源未登录，请通过 SSH 转发 noVNC 完成登录后重试。',
    'LOGIN_TIMEOUT': '规定时间内未能确认登录，请通过 SSH 转发 noVNC 核实登录状态。',
    'LOGIN_UNKNOWN': '无法确认来源登录状态。',
    'SEARCH_EMPTY': '检索没有返回可用书目。',
    'SEARCH_PARSE': '未能识别检索页面或书目格式。',
    'OWNER_FAILED': '常驻浏览器未能完成本次操作。',
}


class Failure(ValueError):
    def __init__(self, code, status=None):
        self.code = code if isinstance(code, str) and code in REASONS else 'OWNER_FAILED'
        self.status = status if (self.code == 'HTTP_REJECTED' and type(status) is int
                                 and 100 <= status <= 599 and not 200 <= status < 300) else None
        super().__init__(REASONS[self.code])


def response_ok(page, response, origin, *, diagnose=False):
    if not page.url.startswith(origin + '/'):
        raise Failure('ORIGIN_REJECTED')
    request = response.request if response else None
    while request is not None:
        if not request.url.startswith(origin + '/'):
            raise Failure('ORIGIN_REJECTED')
        request = request.redirected_from
    if not response or not response.ok:
        if diagnose and response is None:
            raise Failure('NO_RESPONSE')
        raise Failure('HTTP_REJECTED', getattr(response, 'status', None) if diagnose else None)


def guard(page, origin):
    if not page.url.startswith(origin + '/'):
        raise Failure('ORIGIN_REJECTED')
    title = page.title().lower()
    if (page.locator('iframe[src*="captcha"], #challenge-form').count()
            or any(word in title for word in ('just a moment', '驗證碼', '验证码', '人機驗證', '人机验证'))):
        raise Failure('CHALLENGE')
    url = page.url.lower()
    path = urlsplit(url).path
    if ('/login' in path or path.startswith(('/signin', '/sign-in'))
            or '/login' in url or page.locator('input[type="password"]:visible').count()):
        raise Failure('LOGIN_REQUIRED')


def authenticated(page, origin, path, budget_ms, signed_in, *, diagnose=False):
    deadline = time.monotonic() + budget_ms / 1000
    try:
        response = page.goto(origin + path, wait_until='domcontentloaded', timeout=budget_ms)
    except Exception:
        raise Failure('NAVIGATION') from None
    response_ok(page, response, origin, diagnose=diagnose)
    while time.monotonic() < deadline:
        guard(page, origin)
        if signed_in(page):
            guard(page, origin)
            if time.monotonic() < deadline:
                return
        remaining = deadline - time.monotonic()
        if remaining > 0:
            page.wait_for_timeout(min(100, remaining * 1000))
    raise Failure('LOGIN_TIMEOUT')
