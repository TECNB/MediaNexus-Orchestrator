import time
from urllib.parse import urlsplit


REASONS = {
    'NAVIGATION': '来源页面未能打开，请检查受限出口和站点响应。',
    'NO_RESPONSE': '页面导航未返回响应。',
    'HTTP_REJECTED': '来源未返回成功响应。',
    'ORIGIN_REJECTED': '页面离开了允许的站点，已停止。',
    'CHALLENGE': '来源要求人工验证，已停止。',
    'LOGIN_REQUIRED': '来源显示登录页面，请检查专属浏览器登录。',
    'LOGIN_TIMEOUT': '规定时间内未能确认登录。',
    'LOGIN_UNKNOWN': '无法确认来源登录状态。',
    'SEARCH_EMPTY': '检索没有返回可用书目。',
    'SEARCH_PARSE': '未能识别检索页面或书目格式。',
    'IPC_TIMEOUT': '专属浏览器未在规定时间内响应。',
    'IPC_FAILED': '专属浏览器通信失败。',
    'OWNER_FAILED': '专属浏览器未能完成本次操作。',
}


def kxo_detail(source, stage, code, value):
    if source != 'KXO' or code != 'LOGIN_REQUIRED' or stage not in ('LOGIN', 'SEARCH') or type(value) is not str:
        return None
    scopes = ('ACCOUNT',) if stage == 'LOGIN' else ('ACCOUNT', 'HOME')
    branches = ('FORM_SUBMIT', 'CONTROL', 'CONTROL_CONFLICT', 'GUARD_PATH', 'GUARD_URL_ONLY', 'GUARD_PASSWORD', 'GUARD_UNCONFIRMED')
    scope, _, branch = value.partition('_')
    return value if scope in scopes and branch in branches else None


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
    if '/login' in path or path.startswith(('/signin', '/sign-in')):
        branch = 'GUARD_PATH'
    elif '/login' in url:
        branch = 'GUARD_URL_ONLY'
    elif page.locator('input[type="password"]:visible').count():
        branch = 'GUARD_PASSWORD'
    else:
        return
    failure = Failure('LOGIN_REQUIRED')
    failure.branch = branch
    raise failure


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
