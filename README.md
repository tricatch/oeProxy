# oe-proxy

`oe-proxy`는 SSL 패스스루(virtual-host) 리버스 프록시 핵심 엔진을, 이 라이브러리를 사용하는
애플리케이션의 DB/웹 프레임워크/i18n 등과 완전히 분리한 독립 라이브러리입니다. 자체 서명 루트
인증서 기반으로 여러 가상 호스트의 HTTPS를 한 포트에서 종료하고, 도메인/경로별로 설정된 백엔드로
요청을 중계합니다.

## 의존성 추가

```kotlin
dependencies {
    implementation("io.github.tricatch:oe-proxy:0.4.0")
}
```

## 최소 사용 예

```java
// 1. CA 인증서/개인키 경로 설정 (없으면 startSslPassServer()가 NotReadyCaException을 던짐)
ReverseProxyServer.setCaFiles(certPath, priKeyPath, priKeyPassword);

// 2. 가상 호스트를 지연 로딩할 SPI 등록 (오너의 userNo, 요청 클라이언트 IP를 받아
//    병합된 vhost YAML 문자열을 반환)
ReverseProxyServer.setVirtualHostsLoader((userNo, clientIp) -> loadYamlFor(userNo, clientIp));

// 3. (선택) 임베딩 애플리케이션이 자체 브랜드의 에러 페이지를 렌더링하고 싶다면 등록
ReverseProxyServer.setErrorPageRenderer(new MyErrorPageRenderer());

// 4. 서버 시작 (SSL 컨텍스트 초기화 포함)
ReverseProxyServer.startSslPassServer();
```

`startSslPassServer()`는 포트를 연 뒤에 돌아옵니다. 포트를 다른 프로그램이 쓰고 있는 등 바인딩 주소를 하나라도 열지
못하면 `ListenException`(`ConfigException`의 하위 클래스)을 던지고, 이전에 시작한 것까지 포함해 아무 리스너도 남기지
않습니다. 지금 열려 있는지는 `ReverseProxyServer.isListening()`으로 알 수 있습니다.

가상 호스트 설정을 직접 적용하려면:

```java
ReverseProxyServer.setVirtualHosts(userNo, virtualHostsConfigYaml);
```

세 가지 런타임 토글(`ipIdentifierEnabled`, `trustInternalCertEnabled`, `internalOnlyUpstream`)은
메모리에만 존재하는 단순 getter/setter이며, 영속화는 임베딩 애플리케이션의 몫입니다.

HTTPS 리스너가 바인딩할 로컬 주소는 `startSslPassServer()` 전에 지정할 수 있습니다. 기본값(`null`)은
모든 인터페이스이며, 이 PC에서 오는 연결만 받으려면 루프백 주소를 넘깁니다:

```java
ReverseProxyServer.setBindAddress(InetAddress.getLoopbackAddress()); // null이면 모든 인터페이스
```

여러 주소에서 받으려면 `setBindAddresses`로 주소마다 리스너를 엽니다(0.3.0부터). 예를 들어 이 PC와
한 네트워크 카드의 네트워크에서만 받으려면 루프백 주소와 그 카드의 주소를 함께 넘깁니다. 주소를 넘기지 않으면
기본값처럼 모든 인터페이스에서 받습니다:

```java
ReverseProxyServer.setBindAddresses(InetAddress.getLoopbackAddress(), InetAddress.getByName("192.168.1.23"));
```

## vhost에 없는 도메인의 기본 경로 (`DefaultRouteResolver`, 0.3.1부터)

vhost에 없는 도메인을 어디로 보낼지 임베딩 애플리케이션이 정할 수 있습니다. 포워드 프록시가 CONNECT
터널의 목적지를 이 프록시로 바꾸면, oe-proxy가 TLS를 종료하고 실제 서버에 HTTPS로 다시 접속하므로
트래픽 이벤트로 내용을 볼 수 있습니다. 기본값은 미등록이며, 이때는 vhost만 처리합니다.

```java
// 단일 오너: 식별 헤더가 없는 요청도 이 오너로 처리
ReverseProxyServer.setDefaultOwner(0L);
// 공인 주소로 나가려면 꺼야 합니다 (기본값은 내부망만 허용)
ReverseProxyServer.setInternalOnlyUpstream(false);

ReverseProxyServer.setDefaultRouteResolver(host -> {
    if (!enabled || excluded(host)) return null;          // null이면 처리하지 않음 (404)
    String ip = hostsFileIp(host);                        // 없으면 null
    return new DefaultRoute(ip != null ? ip : host, 443, 300_000);
});

ReverseProxyServer.setDefaultRouteResolver(null);         // 해제
```

`DefaultRoute(connectHost, port, readTimeoutMs)`에서 `connectHost`는 접속할 이름이나 IP입니다. 요청한
도메인과 달라도 SNI와 인증서 검증에는 요청한 도메인을 씁니다. `readTimeoutMs`가 `0`이면 프록시에 설정된
읽기 타임아웃(기본 30초)을 씁니다.

처리 순서:

| 상황 | 결과 |
| --- | --- |
| 도메인이 vhost에 있음 | vhost대로 처리. 맞는 경로가 없으면 404이며 기본 경로로 넘기지 않음 |
| vhost 목록을 읽지 못함(로더 예외, 잘못된 YAML) | 503. 개발 서버로 갈 요청이 실제 사이트로 새지 않도록 기본 경로로 넘기지 않음 |
| vhost에 없거나 켜진 vhost가 하나도 없음 | 아래 규칙을 통과하면 resolver가 정한 곳으로 중계 |

라이브러리가 강제하는 규칙(끌 수 없음):

- **루프백 클라이언트만** 쓸 수 있습니다. 그 밖의 주소에서 온 요청은 resolver가 없을 때와 같이 404 또는
  503을 받습니다.
- **Host와 SNI가 같아야** 합니다. 다르면 421입니다. keep-alive 연결의 요청마다 검사합니다.
- CONNECT 메서드와 절대 URL 형식의 요청 대상은 400입니다. 여러 개의 Host 헤더는 vhost로 가는 요청에서도 400입니다.
- **목적지가 이 프록시 자신이면** 404입니다.
- **업스트림 인증서는 항상 검증**합니다. `trustInternalCertEnabled`는 적용되지 않으며, 신뢰 저장소는
  JVM의 cacerts입니다. 자체 서명 서버는 502가 되므로 vhost로 등록해서 쓰십시오.
- `internalOnlyUpstream`은 그대로 적용됩니다.

사용할 때 주의할 점:

- 이 PC에서 프록시로 중계하는 프로그램(포워드 프록시 등)을 거친 요청은 모두 루프백 클라이언트로
  보입니다. 어떤 기기를 들일지는 그 프로그램이 정해야 합니다.
- CONNECT의 목적지는 프록시에 전달되지 않고 SNI와 Host로만 알 수 있습니다. IP 주소, 밑줄(`_`)이 든 이름
  등 SNI로 쓸 수 없는 대상과 443이 아닌 포트는 이 프록시로 보내지 말고 터널 그대로 두십시오.
- resolver는 해당 요청마다 호출되므로 빨리 돌아와야 합니다. 켜진 vhost가 없으면
  `VirtualHostsLoader`도 요청마다 호출됩니다.
- HTTP/1.1로만 중계하므로 gRPC는 쓸 수 없습니다. 클라이언트 인증서가 필요한 서버와 인증서를 고정한
  앱도 중계할 수 없으니 제외하십시오.
- 이름이 여러 주소로 해석되면 첫 주소로만 접속합니다.

## 요청 처리 규칙과 한도 (0.3.1부터)

vhost와 기본 경로에 공통으로 적용됩니다.

| 항목 | 동작 |
| --- | --- |
| Host 매칭 | 적힌 그대로를 먼저 찾고, 없으면 대소문자, 기본 포트(`:443`), 끝의 점을 무시하고 찾음 |
| 경로 매칭 | 쿼리(`?` 뒤)를 뺀 경로로 location을 고름. 업스트림에는 쿼리까지 그대로 전달 |
| 경로 우선순위 | 적은 순서와 관계없이 더 구체적인 경로가 먼저. `*`가 없는 경로를 먼저 보고, 같은 자리에서는 글자, `?`, `*`, `**` 순(`/api/*`가 `/api/**`보다 먼저) |
| 자기 자신으로 가는 vhost | 백엔드 주소가 이 프록시의 리스너이면 접속하지 않고 502 |
| 헤더 한도 | 한 줄 64KB, 전체 256KB, 1000줄. 넘으면 요청은 연결을 닫고, 응답은 502 |
| 도중에 끊긴 헤더 | 빈 줄 전에 연결이 끝나면 메시지로 보지 않음. 요청은 전달하지 않고, 응답은 502 |
| 백엔드 이름 | vhost 백엔드의 이름이 여러 주소로 해석되면, 거절당할 때마다 다음 주소로 접속(`localhost`의 `127.0.0.1`과 `::1` 등). 시간 초과이면 멈춤 |
| 본문을 받기 전의 오류 | 오류로 답한 뒤 요청 본문을 읽어서 버리고 닫음(최대 10초, 2초 동안 오지 않으면 중단). 클라이언트가 응답을 받지 못하고 끊기는 일을 막음 |
| 업스트림 연결 재사용 | 유지하던 연결을 백엔드가 막 닫아 응답이 한 바이트도 오지 않으면, 본문이 없는 GET·HEAD는 새 연결로 한 번만 다시 보냄. 다른 메서드는 이미 보낸 뒤라면 중복 처리될 수 있어 502 |
| 메서드 | 대문자로 된 토큰(32자 이하). `PROPFIND` 같은 확장 메서드 포함 |
| 프로토콜 | 요청 줄의 버전은 `HTTP/1.1`, `HTTP/1.0`만 허용 |
| 모호한 요청 | 줄 안의 CR·NUL, 요청 줄의 제어문자, 잘못된 헤더 이름, 부호가 있거나 빈 `Content-Length`, HTTP/1.0의 `Transfer-Encoding`은 400 |
| 정리해서 받는 응답 | 백엔드 응답에만 적용. 같은 값의 `Content-Length`가 여러 개면 하나로 줄이고, `Transfer-Encoding`과 함께 온 `Content-Length`는 버리고, 여러 줄로 나뉜 헤더는 한 줄로 합쳐 전달. 값이 서로 다르면 502 |
| chunked 본문 | 크기 줄이나 trailer 안에 CR이 있으면 전달하지 않고 연결 종료. 크기 줄은 4KB, trailer는 한 줄 64KB까지 |
| 1xx 응답 | 100, 103 등은 그대로 전달. 요청의 최종 응답으로 세지 않음 |
| WebSocket | 업스트림이 101로 승인한 뒤에만 프레임 중계. 본문이 있는 업그레이드 요청은 400, 요청하지 않은 101과 WebSocket이 아닌 101은 502 |
| WebSocket 종료 | 한쪽이 끝나면 반대쪽을 최대 1초 기다린 뒤 닫음. 양방향 모두 5분 동안 데이터가 없으면 닫음(한쪽만 계속 보내는 연결은 유지) |
| 읽기 타임아웃 | 응답 시작은 요청을 마지막으로 보낸 시점부터 셈. 연결이 유휴였던 시간과 업로드가 진행 중인 시간은 포함하지 않음. 응답이 시작된 뒤에는 5분(읽기 타임아웃이 더 길면 그 시간)까지 조용해도 기다림 |
| 길이 없는 응답이 도중에 끊김 | 클라이언트 연결도 비정상 종료(RST)로 끊어, 잘린 본문이 완전한 것으로 보이지 않게 함 |
| 유휴 연결 | 업스트림이 닫으면 클라이언트 연결도 응답 없이 닫음 |

## 다른 프록시를 거쳐 접속하기 (`UpstreamProxyResolver`)

업스트림에 직접 접속하지 않고 다른 HTTP 프록시(사내 프록시 등)를 거치게 합니다. 등록하지 않으면 모두 직접
접속합니다.

```java
var company = InetSocketAddress.createUnresolved("proxy.company.com", 8080);
ReverseProxyServer.setInternalOnlyUpstream(false);
ReverseProxyServer.setUpstreamProxyResolver((host, port) ->      // vhost의 백엔드. null이면 직접 접속
        host.endsWith(".company.com") ? null : company);
new DefaultRoute("example.com", 443, 300_000, company);         // 기본 경로는 네 번째 값으로 지정
```

- http 백엔드도 `CONNECT host:port` 터널로 접속합니다. 요청의 `Host`가 그대로 전달되지만, 443 외의 포트에 `CONNECT`를
  허용하지 않는 프록시에서는 502가 됩니다. 프록시 인증(407)은 지원하지 않습니다.
- 백엔드의 이름은 여기서 찾지 않고 프록시에 그대로 보냅니다. 주소를 알 수 없으므로 인증서를 항상 검증하고
  (`setTrustInternalCertEnabled`는 적용되지 않음), `setInternalOnlyUpstream(true)`(기본값)이면 접속하지 않고 502로 답합니다.
- 프록시의 `CONNECT` 응답은 10초까지 기다립니다(연결 타임아웃이 더 길면 그 시간까지). 프록시에 접속하는 시간은 따로 셉니다.
- 프록시에 접속할 수 없거나 프록시가 거절하면 이유를 담은 502로 답하며, 직접 접속으로 바꾸지 않습니다.
- 요청마다 묻고, 답이 바뀌면 유지 중이던 업스트림 연결을 새로 엽니다. 콜백은 이름 조회 없이 빨리 끝나야 합니다.

## 요청·응답 바꾸기 (`RewriteRules`, 0.4.0부터)

중계하는 요청과 응답을 규칙대로 바꿉니다. vhost와 기본 경로(`DefaultRouteResolver`)로 가는 요청 모두에
적용됩니다. 규칙 문법과 검사는 라이브러리가 가지고 있고, 애플리케이션은 YAML 텍스트를 넘기기만 합니다.

```java
List<RewriteProblem> problems = RewriteRules.problems(yaml); // 편집기용: 줄 번호(0부터)와 코드
ReverseProxyServer.setRewriteRules(RewriteRules.parse(yaml)); // 문제가 있으면 IllegalArgumentException
ReverseProxyServer.setRewriteFileAccess(true);                // body.file 허용 (기본 꺼짐)
ReverseProxyServer.setRewriteRules(null);                     // 규칙 해제
```

```yaml
- name: 사용자 API 목업             # 선택. 적용된 곳에 표시되는 이름 (없으면 #순번)
  enabled: true                    # 선택. 기본 true
  match:
    host: api.example.com          # 필수. 이름, 또는 *.example.com (그 아래 모든 이름)
    path: /v1/users/**             # 선택. 쿼리를 뺀 경로의 Ant 패턴(목록 가능). 기본 /**
    method: [GET, POST]            # 선택. 기본은 모든 메서드
  request:
    url:                           # 선택. 경로와 쿼리에서 찾아 바꾸기 (주소에 인코딩된 그대로)
      replace: [ { find: "/v1/", with: "/v2/" } ]
    query:                         # 선택. url.replace 다음에 적용
      - "debug=1"                  # 설정 (없으면 끝에 추가). 인코딩하지 않은 글자로 씀
      - "--token"                  # 삭제
    header:
      - "X-Debug: 1"               # 설정 (같은 이름의 줄을 모두 바꿈)
      - "--Cookie"                 # 삭제
    body:                          # 선택. response.body와 같은 형식
      replace: [ { find: '"role":"user"', with: '"role":"admin"' } ]
  response:
    mock: true                     # 선택. 업스트림에 보내지 않고 프록시가 바로 응답
    status: 200                    # 선택. 200~599
    delay: 3000                    # 선택. 응답을 보내기 전에 기다릴 시간(밀리초), 1~120000
    header:
      - "--Content-Security-Policy"
    body:                          # 선택
      text: |                      # 본문 전체를 바꿈. text와 file은 함께 쓸 수 없음
        {"users": []}
      # file: /abs/path/users.json # 절대 경로. 응답마다 읽음, 16MB까지
      replace:                     # 본문 글자 찾아 바꾸기. 차례로 적용
        - { find: '"admin":false', with: '"admin":true' }
        - { find: 'id=([0-9]+)', with: 'id=$1-test', regex: true }   # Java 정규식, $1은 그룹
```

- 켜진 규칙 중 요청에 맞는 것이 **모두** 문서 순서대로 적용됩니다. 헤더 변경과 `replace`는 차례로 쌓이고,
  상태 코드, 지연, 본문 전체(`text`/`file`)는 마지막으로 정한 규칙이 이깁니다.
- `delay`는 업스트림의 응답이 오기 시작한 뒤(`mock`이면 요청을 다 받은 뒤) 그 시간만큼 기다렸다가 응답을 보냅니다.
  실제 응답 시간에 더해지며, 프록시의 읽기 타임아웃(504)에는 들어가지 않습니다. 502·504처럼 프록시가 만든
  오류 페이지와 WebSocket에는 적용되지 않습니다. `RES_REWRITE` 이벤트는 기다린 뒤에 만들어집니다.
- `url`과 `query`는 라우팅 전에 적용됩니다. 규칙의 `match`는 받은 그대로의 경로로 판단하고, vhost의 location은
  바뀐 경로로 고릅니다. 호스트는 바꿀 수 없습니다. `query`의 이름과 값은 프록시가 퍼센트 인코딩하고, 같은 이름이
  여러 개면 첫 자리에 하나만 남깁니다. 나머지 파라미터는 받은 그대로입니다. `url.replace`의 결과에 공백, `#`,
  ASCII가 아닌 글자가 있으면 인코딩합니다. WebSocket 업그레이드 요청에도 적용됩니다.
- `replace`는 본문 전체를 정한 규칙이 있으면 그 본문에, 없으면 원래 본문에 적용됩니다. 원래 본문을 고칠
  때는 본문을 끝까지(16MB까지, `MAX_BODY`) 모은 뒤 chunked 틀과 gzip·deflate 압축을 풀고,
  `Content-Type`의 charset(없으면 UTF-8)으로 읽어 바꾼 다음, 압축 없이 `Content-Length`를 붙여 보냅니다.
  응답 본문을 고치는 요청은 `Accept-Encoding`을 `gzip, deflate`로 바꿔 보냅니다(br·zstd는 풀 수 없음).
- 응답의 상태 코드, 헤더, 본문을 바꾸는 규칙이 맞으면 GET·HEAD 요청의 `If-None-Match`와 `If-Modified-Since`를
  지우고 보냅니다. 304가 오면 브라우저가 규칙이 적용되지 않은 캐시를 쓰기 때문입니다. 지운 헤더가 있으면
  `REQ_REWRITE`가 만들어집니다. 본문을 통째로 바꾸는 규칙(`text`/`file`)이면
  `Range`와 `If-Range`도 지웁니다. `replace`만 있으면 그대로 보내고, 본문의 일부만 온 응답(206)은 고치지 않고
  전달합니다(note는 `body.partial`).
- 규칙이 바꾼 응답(상태 코드, 헤더, 본문, `mock`)은 `Expires`를 지우고 `Cache-Control: no-store`로 보냅니다.
  규칙을 끈 뒤에도 브라우저가 캐시에 남은 바뀐 응답을 쓰기 때문입니다. 본문을 바꾸면 `ETag`와 `Last-Modified`도
  지웁니다. 규칙이 직접 정한 헤더는 그대로 두며,
  `delay`만 있는 규칙은 해당하지 않습니다.
- 고칠 수 없는 본문(16MB 초과, 다른 압축, 텍스트가 아님, 바꿀 글자가 charset에 없음, 도중에 끊김)은 받은 그대로 보내고 이유를
  note로 남깁니다. 서버가 보낸 응답이 이벤트 스트림(`text/event-stream`)이면 끝나지 않을 수 있어 `replace`를 적용하지 않고
  오는 대로 보냅니다(note는 `body.stream`). 16MB를 넘는 chunked 본문은 모아 둔 부분부터 그대로 이어서 보냅니다.
- 규칙이 잘못되어 바꿀 수 없으면 원래 메시지 대신 502로 답하고 연결을 닫습니다: `body.file`을 읽을 수 없거나
  16MB를 넘거나 파일 접근이 꺼져 있음, `with`의 정규식 그룹이 없음, 정규식이 너무 깊게 재귀함(긴 본문에 `(.|\n)*` 등. `(?s).*?`로 쓰면 됨), 바꾼 URL이 `/`로 시작하지 않음. URL과 요청
  본문의 오류이면 요청을 업스트림에 보내지 않습니다. 이유는 `RES_REWRITE`의 note에 있고(보내지 않았으면
  `isMocked()`도 true), 페이지는 `ErrorPageRenderer.rewriteFailed`로 바꿀 수 있습니다.
- 요청 본문을 바꾸거나 `mock`으로 답할 때는 프록시가 본문을 먼저 받습니다. `Expect: 100-continue`가 있으면 프록시가
  `100 Continue`로 답하고, 그 헤더는 업스트림에 보내지 않습니다.
- `Content-Length`, `Transfer-Encoding`, `Connection`, `Upgrade`는 바꿀 수 없습니다(`PROTECTED_HEADERS`).
  본문을 바꾸면 프록시가 `Content-Length`를 새로 붙이고, 규칙이 직접 정하지 않는 한 `Content-Encoding`을
  지웁니다. 업스트림의 본문은 끝까지 읽어서 버리므로 keep-alive 연결은 그대로 이어집니다.
  2초 안에 다 읽지 못하면 연결을 닫습니다. 이벤트 스트림과 길이 없는 본문은 읽지 않고 `Connection: close`로 답합니다.
- HEAD 요청과 204·304 응답에는 본문을 보내지 않습니다. 본문을 바꾸는 규칙이 맞는 HEAD 응답에서는 `Content-Length`를 지웁니다. 상태 코드를 204·304로 바꾸면 업스트림의 본문을
  버리고, 204·304를 본문이 있는 상태로 바꾸면 `Content-Length: 0`을 붙입니다.
- `mock: true`인 규칙이 하나라도 맞으면 요청을 업스트림에 보내지 않습니다. 라우팅보다 먼저 판단하므로
  업스트림이 꺼져 있거나 없는 이름이어도 응답합니다. 요청 본문은 끝까지 읽어 버리고, 상태 코드(기본 200),
  응답 헤더, 본문(`text`/`file`, 없으면 빈 본문, `replace` 적용)에 `Content-Length`를 붙여 보냅니다.
  요청이 `Connection: close`이거나 HTTP/1.0이면 응답 후 연결을 닫습니다. WebSocket 업그레이드 요청에는
  적용되지 않습니다. 모니터의 `RES_REWRITE`는 `isMocked()`가 true이고 `RES_HEADER`는 없습니다.
- WebSocket의 101 응답은 바꾸지 않습니다(업그레이드 요청의 헤더는 바뀝니다).
- `body.file`은 `setRewriteFileAccess(true)`일 때만 읽습니다. 규칙을 쓰는 사람이 이 프로세스의 파일을
  어차피 읽을 수 있는 곳(데스크톱 앱 등)에서만 켜세요.
- 규칙은 모든 오너에게 적용됩니다. 여러 오너가 함께 쓰는 서버에서는 설정하지 마세요.
- 검사 결과(`RewriteProblem.code()`)는 `RewriteRules.P_*` 상수 중 하나입니다. 라이브러리는 UI 언어를
  모르므로 애플리케이션이 코드를 자기 메시지로 바꿔 보여 줍니다.
- 모니터 이벤트: 규칙이 무언가를 바꾸면 `REQ_REWRITE`(바뀐 요청 줄과 헤더)와 `RES_REWRITE`(바뀐 응답 헤더)가
  더해집니다. `getRules()`는 적용된 규칙 이름, `RES_REWRITE`의 `getNote()`는 본문을 바꾸지 못한 이유
  (`RewriteRules.N_*`) 또는 null입니다. 요청 본문을 그대로 보낸 이유는 `REQ_REWRITE`의 `getNote()`에 있습니다.
  `REQ_HEADER`/`RES_HEADER`는 계속 받은 그대로의 헤더이고, 본문을 바꾼 메시지의 `REQ_BODY`/`RES_BODY`는
  보낸 본문(압축 없음)입니다.

## 0.4.0에서 올릴 때

- **앞 요청의 응답이 다음 요청의 응답으로 가던 문제를 고쳤습니다.** 유지하던 업스트림 연결에서, 연결이 쉰 시간과 응답을
  기다린 시간의 합이 읽기 타임아웃을 넘으면 이미 전달한 응답이 다시 나갈 수 있었습니다(0.3.1, 0.4.0).
- **오너 식별 헤더(`setIdentifierHeaderName`)를 업스트림에 보내지 않습니다.** 백엔드가 이 값을 읽고 있었다면 더는 받지
  못합니다. 모니터의 `REQ_HEADER`에는 그대로 나옵니다.
- 규칙이 바꾼 응답은 캐시되지 않게 보내고, 본문을 통째로 바꾸는 규칙은 Range 요청에도 전체 본문으로 답합니다.
  206 응답에는 `replace`를 적용하지 않습니다(새 note `RewriteRules.N_BODY_PARTIAL`).
- 한쪽만 데이터를 보내는 WebSocket을 5분마다 끊지 않습니다.
- 도메인 인증서를 만료 이틀 전부터 새로 발급합니다. 전에는 180일 넘게 재시작하지 않으면 만료된 인증서를 보냈습니다.
- 같은 HTTPS 백엔드를 쓰는 두 vhost가 업스트림 연결을 함께 쓰지 않습니다. 전에는 앞 도메인의 SNI로 보낼 수 있었습니다.
- 본문 없는 요청을 보내다 업스트림이 끊어도 502로 답합니다.
- 클라이언트와 업스트림 소켓에 `TCP_NODELAY`를 켭니다.
- 응답을 읽지 않는 클라이언트나 업로드를 읽지 않는 백엔드가 있어도 `startSslPassServer()`로 다시 시작할 때 멈추지 않습니다.
- 업로드를 다 받지 않고 길이 없는 응답으로 거절한 백엔드의 응답이 바로 끝납니다. 전에는 읽기 타임아웃까지 기다렸습니다.
- `/api`와 `/api/`를 다른 백엔드로 적으면 `/api` 요청이 `/api`의 백엔드로 갑니다.
- 요청 앞의 빈 줄(4개까지)을 무시합니다. 전에는 400이었습니다.
- 프록시가 만든 오류 응답도 HEAD 요청에는 본문을 보내지 않습니다.
- 204·304를 본문이 있는 상태로 바꾸는 규칙에서 클라이언트가 오지 않을 본문을 기다리던 경우를 고쳤습니다.
- 규칙이 `Content-Encoding`을 지워도 `replace`는 받은 압축 방식으로 풀어 적용합니다.
- 고치지 않고 받은 그대로 보내는 본문은 `ETag`, `Last-Modified`, `Content-Encoding`도 받은 그대로이고, 모니터에도
  본문 이벤트가 나옵니다.
- 규칙의 `text`는 응답(또는 요청)의 `Content-Type`이 정한 charset으로 보냅니다. 그 charset에 없는 글자가 있으면
  UTF-8로 보내고 헤더의 charset도 `utf-8`로 바꿉니다. 전에는 항상 UTF-8이어서 EUC-KR 페이지에서 깨졌습니다.
- 규칙이 `Content-Type`의 charset을 바꾸면 `replace`는 받은 charset으로 읽어 새 charset으로 보냅니다. 새 `Content-Type`에 charset이 없으면 받은 charset
  그대로 보냅니다.
- URL을 바꾸는 규칙이 UTF-8이 아닌 바이트를 망가뜨리지 않고 퍼센트 인코딩합니다.
- Host 헤더가 여러 개인 요청은 vhost로 가더라도 400입니다.
- 여러 줄로 나뉜 `Connection` 헤더를 하나로 읽습니다. 전에는 이런 WebSocket 요청이 502였습니다.
- 업로드를 읽다 멈춘 백엔드나 읽기를 멈춘 클라이언트와의 연결이 남지 않습니다.
- `/api/*`와 `/api/*/`를 다른 백엔드로 적으면 `/api/users`가 `/api/*`의 백엔드로 갑니다.
- 연결 하나를 처리하다 `Error`가 나도 리스너가 끝나지 않습니다.
- RSA가 아닌 CA(EC, Ed25519 등)이면 `startSslPassServer()`가 `ConfigException`을 던집니다. 전에는 시작은 되고 모든
  핸드셰이크가 실패했습니다.
- CA 이름에 쉼표 같은 특수문자를 쓸 수 있습니다.
- 소비자에서 `OutOfMemoryError` 같은 `Error`가 나도 모니터의 작업 스레드가 줄지 않습니다.
- `setVirtualHosts`에 빈 YAML을 주면 라우팅 테이블을 비웁니다. 전에는 `NullPointerException`이었습니다.
- `removeEventConsumer`가 같은 채널에 나중에 등록한 소비자를 지우지 않습니다.
- Java가 쓰지 못하는 charset(ISO-2022-CN 등)의 본문에 `replace`가 맞아도 연결을 끊지 않고 받은 그대로 보냅니다.
- `CaGenerator`가 개인키를 처음부터 소유자만 읽을 수 있는 파일에 쓰고, 권한을 바꾸지 못하면 경고를 남깁니다(POSIX).
  새 CA로 바꾸다 실패하면 원래 인증서와 키를 그대로 둡니다. 인증서와 키가 짝이 아니면 `startSslPassServer()`가
  `ConfigException`을 던집니다.
- **`startSslPassServer()`가 포트를 열지 못하면 `ListenException`을 던집니다.** 전에는 로그만 남기고 정상으로
  돌아왔습니다. 바인딩 주소가 여러 개일 때 하나만 실패해도 나머지까지 열지 않습니다.
- **vhost location을 고를 때 쿼리를 보지 않습니다.** `/login`이 `/login?next=1`에도 맞습니다. 전에는 맞지 않아
  `/**` 같은 다른 location으로 갔으므로, 요청이 가는 백엔드가 달라질 수 있습니다.
- **vhost location은 더 구체적인 경로가 이깁니다.** `/api/*`와 `/api/**`를 함께 적으면 전에는 `/api/*`가 한 번도
  선택되지 않았습니다. 이런 경로를 함께 쓰던 설정은 요청이 가는 백엔드가 달라질 수 있습니다.
- **쓸 수 없는 vhost 설정을 받지 않습니다.** `http`/`https`가 아니거나 호스트가 없는 주소, 1~65535 밖의 포트, 빠진
  `domain`, 빈 `path` 항목은 `IllegalArgumentException`입니다. 전에는 저장된 뒤 그 도메인만 실패했지만, 이제는 문서
  전체가 거절됩니다. 저장해 둔 설정을 불러오는 애플리케이션은 미리 확인하세요.
- 본문을 통째로 바꾸거나 상태를 204·304로 바꾸는 규칙이 끝나지 않는 응답(SSE 등)에 맞아도 연결이 멈추지 않습니다.
  SSE 응답의 `replace`는 적용하지 않고 그대로 보냅니다(새 note `RewriteRules.N_BODY_STREAM`).
- 큰 chunk가 나뉘어 오면 다 모일 때까지 기다리지 않고 오는 대로 전달합니다.
- `--monitor=full`이 `Content-Length: 0`인 요청과 응답도 바로 출력합니다.
- **응답이 시작된 뒤에는 읽기 타임아웃 대신 5분을 기다립니다.** heartbeat 없는 SSE 등이 30초 만에 끊기지 않습니다.
  대신 도중에 멈춘 백엔드를 알아채는 데 더 걸립니다. `DefaultRoute.readTimeoutMs`도 응답이 시작될 때까지의 시간입니다.
- 128자가 넘는 chunk 크기 줄과 trailer를 전달합니다. 전에는 응답이나 업로드가 잘렸습니다.
- 백엔드 응답의 중복된 `Content-Length`와 나뉜 헤더를 502로 거절하지 않고 정리해서 받습니다. 요청에는 계속 엄격합니다.
- 받을 수 없는 백엔드 응답의 502 페이지에 이유가 나옵니다.
- 재시작할 때 처리되지 않은 `NullPointerException`이 로그에 남지 않습니다.
- 수천 자가 넘는 긴 경로에서 응답 없이 연결이 끊기거나, `/**/*.js` 같은 패턴에서 오래 멈추던 문제를 고쳤습니다.
  경로 매칭 결과는 같고, `ant-style-path-matcher` 의존성이 없어졌습니다.
- 라우팅 테이블을 불러오는 중에 설정이 바뀌면 다음 요청이 다시 불러옵니다. 전에는 옛 테이블이 남을 수 있었습니다.
- `setCaFiles`에 폴더 없이 파일 이름만 주어도 됩니다.
- `HttpEventMonitorConsumer`는 쓰기에 실패하면 `IOException`을 던지고 등록이 해제됩니다.
- 백엔드가 이 프록시 자신인 vhost는 끝없이 반복 접속하는 대신 502로 답합니다.
- 본문을 고치는 Rewrite 규칙이 있을 때, 도중에 끊긴 본문을 완전한 메시지로 바꿔 보내지 않습니다. 받은 데까지
  원래 `Content-Length`나 chunked 틀로 보내고 연결을 닫습니다(note는 `body.read`).
- 응답을 바꾸는 규칙이 맞는 GET·HEAD 요청은 조건부 헤더를 지우고 보내므로, 캐시가 있어도 규칙이 적용됩니다.
- 고칠 응답 본문을 모으는 중 업스트림이 끊기거나 정규식이 너무 깊게 재귀하면 연결만 닫지 않고 502(시간 초과는
  504)로 답합니다. `mock` 응답이 늦어지는 동안 업스트림의 유휴 연결이 닫혀도 응답이 사라지지 않습니다.
- 프록시가 만든 오류 응답도 `RES_HEADER`와 `RES_BODY` 이벤트를 만듭니다. 파싱이나 라우팅 전에 거절한 요청(400, 503)은
  `REQ_HEADER`도 만듭니다. `--monitor`에도 이제 나옵니다.
- 백엔드에 접속할 수 없거나 라우팅할 수 없는 큰 업로드도 연결이 끊기지 않고 오류 페이지를 받습니다.
- 유지하던 업스트림 연결이 닫히는 순간에 나간 GET·HEAD를 새 연결로 한 번 다시 보냅니다. 전에는 502였습니다.
- 업로드 도중 백엔드가 끊어도 클라이언트가 502를 받습니다.
- 도중에 끊긴 응답 헤더를 빈 200으로 전달하지 않고 502로 답합니다.
- vhost 백엔드가 `localhost`이고 서버가 `::1`에서만 열려 있어도 접속합니다. `-Djava.net.preferIPv4Stack=true`이면
  (독립 실행의 시작 스크립트 포함) IPv6 주소는 쓰지 않습니다.
- HTTPS 백엔드에 다시 접속할 때 TLS 세션을 재사용합니다. 신뢰 저장소는 파일이 바뀌었을 때만 다시 읽습니다.
- 사유 문구가 없는 상태 줄(`HTTP/1.1 200`)을 받습니다. 전에는 502였습니다.
- 모니터 이벤트가 처리되지 못하고 쌓이면 본문은 합쳐서 64MB까지만 기다립니다. 넘는 본문 이벤트는 버립니다.
- `HttpEventManager.shutdown()`이 쉬는 작업 스레드를 10초 동안 기다리지 않습니다.
- `mergeVhostYaml`이 읽지 못한 vhost 문서를 경고 로그로 남깁니다.
- 라이브러리가 쓰지 않는 `BrowserUtil`, `ProxyClientToUserMap`, `VThreadExecutor.getExecutor()`는 `@Deprecated`입니다.
- 요청 본문을 고치는 Rewrite 규칙이 있을 때, 읽기 타임아웃보다 오래 걸리는 업로드가 504가 되지 않습니다.

## 0.3.1에서 올릴 때

- **vhost location의 `header:`(요청 헤더 추가·삭제)를 없앴습니다.** 같은 일은 Rewrite 규칙의
  `request.header`로 합니다. `header:`가 남아 있는 vhost YAML은 오류 없이 읽히지만 그 줄은 무시됩니다.
  `VirtualLocation.getHeader()`, `VirtualPath.getAddHeader()`/`getRemoveHeader()`가 없어졌습니다.
- 이벤트 종류에 `REQ_REWRITE`, `RES_REWRITE`가 더해졌습니다. 규칙을 설정하지 않으면 만들어지지 않습니다.

## 0.3.0에서 올릴 때

API는 추가만 있으며, 동작은 다음이 달라집니다.

- **보안 수정이 포함되어 있습니다. 0.3.0 이하는 0.3.1로 올려 주세요.**
- 위 표의 "모호한 요청", "chunked 본문", "WebSocket", "헤더 한도" 규칙에 맞지 않는 요청은 이제 전달하지 않습니다.
- keep-alive 중 목적지가 바뀔 때의 응답 유실, 본문보다 먼저 온 응답에서의 멈춤, 유휴 연결에 끼어들던
  502, 잘못 계산되던 504, 업스트림 HTTPS 소켓 누수, 길이 없는 스트림(SSE 등)의 전달 지연을 고쳤습니다.
- JDK 25에서 실패하던 TLS 1.2 재접속을 고쳤습니다. JDK 25에서는 세션을 재사용하지 않고 전체 핸드셰이크를
  다시 합니다.
- 64자를 넘는 도메인의 인증서를 발급합니다(`gotpache-keytool` 0.1.1). 기존 CA는 다시 만들 필요가 없습니다.
- 대소문자나 `:443`만 달라 404이던 Host가 vhost에 매칭됩니다.
- 1xx 응답(101 제외)은 `RES_HEADER` 이벤트를 만들지 않습니다.
- 정상적인 연결 종료는 DEBUG, 클라이언트와의 TLS 핸드셰이크 실패는 스택 없는 WARN으로 기록합니다.

## 오너 식별 헤더

여러 오너를 다루는 임베딩 애플리케이션은 요청마다 오너를 식별하는 HTTP 헤더를 붙여 보냅니다.
라이브러리에는 기본 헤더 이름이 없습니다. 임베딩 애플리케이션이
`ReverseProxyServer.setIdentifierHeaderName(String)`으로 자신이 쓰는 헤더 이름을 지정해야 하며,
지정하기 전에는 식별 헤더를 전혀 읽지 않습니다(IP 클레임이나 기본 오너로만 식별). 프록시만 읽는 헤더이므로
업스트림에는 보내지 않습니다:

```java
ReverseProxyServer.setIdentifierHeaderName("X-My-App-Owner");
```

헤더 이름은 공백일 수 없고 대소문자 구분 없이 매칭되며, `null`을 넘기면 다시 읽지 않는 상태가 됩니다.
잘못된 값이 온 경우의 오류 메시지에도 현재 설정된 헤더 이름이 그대로 노출됩니다(`getIdentifierHeaderName()`).

독립 실행(standalone) 모드는 단일 소유자 모드이므로 이 헤더를 전혀 쓰지 않습니다 - 모든 요청이
`ReverseProxyServer.setDefaultOwner`로 지정된 단 하나의 오너로 해석됩니다.

## 오너 식별자 인코딩 (`IdentifierCodec`)

식별 헤더에 담긴 값을 오너 id로 바꾸는 방법은 `tricatch.oe.proxy.spi.IdentifierCodec` 인터페이스로
분리되어 있으며, 라이브러리는 특정 인코딩 방식을 강제하지 않습니다:

```java
public interface IdentifierCodec {
    String encode(long ownerId);
    Long decode(String value);
}
```

기본값은 `PlainIdentifierCodec`으로, 헤더 값을 오너 id의 10진수 문자열 그대로 신뢰합니다(예:
`"42"`). 이 기본값은 인증이 전혀 없으므로, 클라이언트가 아무 오너 id나 자유롭게 주장할 수 있다는
뜻입니다 - 단일 소유자(독립 실행) 배포처럼 이 헤더를 신뢰할 수 있는 환경에서만 적합합니다.

여러 오너를 다루면서 이 헤더가 신뢰할 수 없는 클라이언트에도 노출되는 배포라면, 위조가 불가능한
자체 코덱(예: HMAC 서명 기반)을 만들어 등록해야 합니다:

```java
ReverseProxyServer.setIdentifierCodec(new MyHmacSignedIdentifierCodec(secret));
```

코덱은 `null`일 수 없으며, `decode()`는 값이 잘못되었을 때 예외 대신 `null`을 반환해야 합니다
(예외를 던지면 요청 처리 자체가 실패합니다). 현재 등록된 코덱은 `getIdentifierCodec()`으로 조회할
수 있습니다.

## 트래픽 이벤트 구독 (`HttpEventManager`)

임베딩 애플리케이션은 `HttpEventConsumer`를 구현해 프록시를 지나가는 트래픽 이벤트(라이브
모니터 등)를 구독할 수 있습니다. `clientId`는 인코딩된 오너 식별자(`IdentifierCodec.encode`
결과), `channelId`는 구독자(예: 브라우저 탭)별 키이며, 같은 오너에 여러 채널을 등록할 수 있습니다.

```java
HttpEventConsumer consumer = new HttpEventConsumer() {
    public String getClientId()  { return ReverseProxyServer.getIdentifierCodec().encode(ownerId); }
    public String getChannelId() { return "my-monitor"; }
    public void process(HttpEvent event) throws IOException {
        System.out.println(event.getType() + " " + event.getRid());
    }
};

HttpEventManager.getInstance().addEventConsumer(consumer);
// ... 구독 종료 시
HttpEventManager.getInstance().removeEventConsumer(consumer);
```

- 이벤트는 해당 오너를 구독하는 소비자가 **있는 동안에만** 만들어집니다. 구독자가 없으면 프록시는
  이벤트를 만들지도 큐에 넣지도 않으므로 추가 비용이 없습니다.
- 워커 스레드(4~8개)는 첫 `addEventConsumer()` 호출 때 시작됩니다. 아무도 구독하지 않는
  프록시(독립 실행 기본값 포함)에서는 스레드가 전혀 만들어지지 않습니다.
- `process()`가 예외를 던지면 그 채널만 구독이 해제되고, 같은 오너의 다른 채널은 영향받지 않습니다.
- 이벤트 종류(`HttpEventType`): `REQ_HEADER`, `REQ_BODY`, `RES_HEADER`, `RES_BODY`, `WS_FRAME`,
  `REQ_REWRITE`, `RES_REWRITE`(Rewrite 규칙이 바꾼 경우만).
  `event.getRid()`가 같은 요청/응답 이벤트를 묶는 요청 id입니다.
  프록시가 직접 만든 오류 응답(400, 404, 421, 502, 503, 504)도 `RES_HEADER`와 `RES_BODY`를 만들므로, 실패한
  요청도 결과까지 보입니다. 업스트림의 `RES_HEADER` 뒤에 Rewrite가 본문을 모으다 실패한 경우에는 `RES_REWRITE`로
  알립니다. 헤더 한도를 넘는 등 응답 없이 닫은 연결에는 응답 이벤트가 없습니다.
  요청 하나에 `RES_HEADER`는 최종 응답(또는 WebSocket의 101) 한 번입니다. 100, 103 같은 중간 응답은
  이벤트가 없습니다.
- 헤더 이벤트(`REQ_HEADER`, `RES_HEADER`)는 `event.getHttpStream()`으로 본문 전송 방식
  (`NONE`, `CONTENT_LENGTH`, `CHUNKED`, `UNTIL_CLOSE`, `WEBSOCKET` 등)를 함께 전달합니다.
  `NONE`/`NULL`이면 이어지는 `REQ_BODY`/`RES_BODY` 이벤트가 오지 않으므로 기다릴 필요가 없습니다.
- `event.getHeaders()`는 이벤트를 만드는 시점의 **스냅샷 복사본**(`HeaderLines.copy()`)입니다.
  프록시가 이후 헤더를 고쳐 써도 영향받지 않습니다. `REQ_HEADER`는 Rewrite 규칙이 적용되기 전,
  클라이언트에게서 받은 그대로의 헤더입니다.
  워커 스레드가 여러 개라 같은 `rid`의 이벤트가 순서대로 처리된다는 보장이 없습니다.
- `HttpEventMonitorConsumer`는 이벤트를 SSE 형식으로 내보내는 기성 구현입니다.

## 빌드

```bash
./gradlew build
./gradlew publishToMavenLocal
```

이 라이브러리를 사용하는 애플리케이션의 저장소와 형제 디렉터리(`../oeProxy`)에 이 프로젝트가
존재하면, 해당 애플리케이션의 `settings.gradle.kts`가 `includeBuild`로 이 프로젝트를 직접
빌드에 포함시켜 Maven Central에 게시되기 전에도 최신 소스로 개발할 수 있습니다.

같은 방식으로 이 프로젝트는 형제 디렉터리 `../gotpache-keytool`이 있으면 그 소스를 빌드에 포함하고,
없으면 Maven Central의 `io.github.tricatch:gotpache-keytool`을 씁니다. 따라서 아직 게시되지 않은 keytool
버전을 참조하는 동안에는 그 디렉터리가 있어야 빌드됩니다.

### 빌드 결과물

`./gradlew build`는 `build/libs/`에 서로 용도가 다른 두 개의 jar를 만듭니다:

- `oe-proxy-0.4.0.jar` - 의존성 미포함, 라이브러리용. 이 프로젝트 자신의 클래스만 담고 있으며
  의존성은 POM(또는 Gradle module metadata)을 통해 해석됩니다. Maven Central에 게시되는
  대상은 이 jar 하나뿐입니다.
- `oe-proxy-0.4.0-all.jar` - 모든 런타임 의존성(slf4j-simple 포함)을 담은 자체 실행형(fat)
  jar. 다른 어떤 것도 클래스패스에 없어도 `java -jar oe-proxy-0.4.0-all.jar`만으로 독립
  실행(standalone) CLI를 바로 쓸 수 있습니다 - 아래 "독립 실행" 절 참고.

## 배포 (Maven Central)

새 `gotpache-keytool` 버전을 참조한다면 **keytool을 먼저** 게시한 뒤 이 라이브러리를 게시합니다. 게시한 뒤
`../gotpache-keytool`이 없는 환경에서 빌드되는지 확인하십시오.

Maven Central(Central Portal) 게시는 vanniktech `com.vanniktech.maven.publish` 플러그인으로 구성되어
있습니다. 아래 키를 `~/.gradle/gradle.properties`에 설정합니다 (값은 저장소에 절대 커밋하지 않습니다):

- `mavenCentralUsername`
- `mavenCentralPassword`
- `signing.gnupg.executable` — gpg 실행 파일 경로 (예: `C:/Program Files/Git/usr/bin/gpg.exe`)
- `signing.gnupg.keyName` — 서명에 쓸 키 ID

서명은 로컬에 설치된 gpg가 수행합니다. 비밀키를 properties 파일에 옮겨 둘 필요가 없고, 키 암호는
서명할 때 gpg-agent의 암호 입력 창(pinentry)으로 묻습니다. `signing.gnupg.keyName`이 없으면 서명을
건너뜁니다.

```bash
./gradlew publishToMavenLocal     # ~/.m2에 게시해 POM/jar 내용을 확인 (서명 키 없이도 동작)
./gradlew publishToMavenCentral   # Central Portal로 서명해서 업로드 (서명 키가 없으면 업로드 전에 실패)
```

`publishToMavenCentral` 후에는 Central Portal의 Deployments 화면에서 검증 결과를 확인하고 직접
Release 합니다. 한 번 릴리스된 버전은 수정하거나 삭제할 수 없으므로, 릴리스 전에 반드시
`publishToMavenLocal` 결과를 확인하세요.

## 독립 실행 (standalone)

임베딩 애플리케이션 없이도, `oe-proxy` CLI 하나로 (1) 자체 서명 루트 CA를 만들고 (2) 라우팅만
적어 넣은 YAML 파일 하나로 리버스 프록시를 띄울 수 있습니다. 단일 소유자 모드이므로, 어떤
오너 식별 헤더 없이도 이 YAML의 라우팅 규칙이 모든 요청에 그대로 적용됩니다
(`ReverseProxyServer.setDefaultOwner` - 여러 오너를 다루는 임베딩 애플리케이션은 이 메서드를
호출하지 않으므로 동작에 영향이 없습니다).

```
oe-proxy ca  [outDir] [--name "<CA 공통 이름>"] [--force]
oe-proxy run <routes.yml> [--ca-dir <dir>] [--allow-external-upstream] [--monitor[=basic|headers|full]]
```

`outDir`/`--ca-dir`의 기본값은 둘 다 `<사용자 홈>/oeProxy/root-ca`입니다 (이 라이브러리를
사용하는 애플리케이션의 자체 root-ca 구조와 동일한 형태).

### 1. CA 생성

```bash
./gradlew installDist
build/install/oe-proxy/bin/oe-proxy ca
```

`<사용자 홈>/oeProxy/root-ca/ca.cer`(인증서)와 `ca.pfx`(개인키, 암호 없음)가 생성됩니다.
`ca.pfx`는 POSIX 파일시스템에서는 소유자 전용 권한(`rw-------`)으로 제한되며, Windows에서는
이 단계가 조용히 건너뛰어집니다(NTFS ACL이 이미 현재 사용자로 제한되어 있기 때문). 이미 두
파일이 존재하면 `--force` 없이는 실패합니다.

`ca.cer`를 OS/브라우저 신뢰 저장소에 등록해야 브라우저가 경고 없이 접속할 수 있습니다:

- **Windows** (관리자 권한 필요): `certutil -addstore -f Root ca.cer`
- **macOS**: `sudo security add-trusted-cert -d -r trustRoot -k /Library/Keychains/System.keychain ca.cer`
- **Firefox**: OS 신뢰 저장소를 쓰지 않고 자체 인증서 저장소를 사용하므로 별도로 가져와야 합니다
  (설정 → 개인정보 및 보안 → 인증서 보기 → 가져오기).

`ca.pfx`(개인키)는 이 CA로 서명된 모든 인증서를 위조할 수 있는 비밀입니다. 안전하게 보관하고,
공개 저장소에 커밋하지 마십시오.

### 2. 라우팅 YAML 작성

`conf/routes.sample.yml`을 참고하십시오. 임베딩 애플리케이션 사용자가 작성하는 것과 동일한
`virtual:` 스키마 하나만 담습니다 (CA 파일 경로는 YAML이 아니라 CLI 옵션으로 주며, 리스닝 포트는
항상 443입니다):

```yaml
virtual:
  - domain: app.test
    location:
      - host: http://127.0.0.1:8080
        path: [ /** ]
```

- `location[].host`의 상대경로는 지원하지 않으며, `http://`/`https://` 백엔드 URL을 그대로 씁니다.
- 기본적으로 백엔드는 내부망 주소(loopback/private/link-local)만 허용됩니다. 외부 백엔드를 쓰려면
  `run` 명령에 `--allow-external-upstream`을 추가하십시오.
- 알 수 없는 최상위 키는 오류가 아니라 경고만 남기고 무시됩니다.

항상 443 포트로 실행하며, 리눅스/macOS에서는 1024 미만 포트를 열려면 관리자(root) 권한이
필요합니다(Windows는 보통 불필요합니다).

### 3. 실행

```bash
build/install/oe-proxy/bin/oe-proxy run ./routes.yml
```

또는 Gradle로 바로:

```bash
./gradlew run --args="ca ./conf"
./gradlew run --args="run ./conf/routes.sample.yml"
```

- 항상 443 포트로 실행합니다. 리눅스/macOS는 1024 미만 포트를 열려면 관리자(root) 권한이
  필요합니다(`sudo` 또는 `setcap`); Windows는 보통 불필요합니다.
- `--ca-dir` 생략 시 `<사용자 홈>/oeProxy/root-ca`(위 `ca` 명령의 기본 출력 위치와 동일)를
  사용합니다.
- 요청을 라우팅하려는 각 도메인을 `/etc/hosts`(또는 Windows의
  `C:\Windows\System32\drivers\etc\hosts`)에서 이 프로세스가 도는 서버의 IP로 매핑해 두어야
  브라우저/클라이언트가 해당 이름으로 접속할 수 있습니다.
- 종료는 `Ctrl+C`(또는 프로세스 종료 신호) - 종료 훅이 "stopping" 로그를 남깁니다.
- routes.yml이 없거나, CA 파일이 없거나(`ca-dir`에 `ca.cer`/`ca.pfx`가 없으면 `oe-proxy ca`를
  먼저 실행하라는 안내가 나옵니다), 포트가 이미 사용 중이면 표준에러에 한 줄 오류 메시지를 남기고
  종료 코드 1로 끝납니다. `-Doe.proxy.debug=true`를 주면 스택 트레이스도 함께 출력합니다.
- `--monitor`를 주면 요청마다 결과를 표준출력(stdout)에 출력합니다. 값 없이 `--monitor`만 쓰면
  `basic`과 같습니다. 이 옵션을 켠 경우에만 이벤트 워커 스레드가 시작됩니다. 요청 하나의 출력은
  한 덩어리로 나가므로 동시 요청의 출력이 서로 섞이지 않습니다.

  | 수준 | 출력 |
  | --- | --- |
  | `basic` | 요청당 한 줄(요약): `시각  METHOD host/path -> 상태  소요시간` |
  | `headers` | 요약 한 줄 + 요청 헤더(`  > `)와 응답 헤더(`  < `) |
  | `full` | `headers` + 요청/응답 본문, 그리고 WebSocket 프레임 |

  `basic` 예:

  ```
  14:03:22.417  GET app.test/api/items?x=1 -> 200  42ms
  ```

  `headers` 예:

  ```
  14:03:22.417  GET app.test/api/items?x=1 -> 200  42ms
    > GET /api/items?x=1 HTTP/1.1
    > Host: app.test
    > Accept: */*
    < HTTP/1.1 200 OK
    < Content-Type: application/json
    < Content-Length: 11
  ```

  `full` 예 (본문이 있으면 각 헤더 블록 바로 뒤에 붙습니다):

  ```
  14:03:22.417  POST app.test/submit -> 200  42ms
    > POST /submit HTTP/1.1
    > Host: app.test
    > Content-Type: application/json
    > Content-Length: 7
    > [body 7 bytes]
    > {"a":1}
    < HTTP/1.1 200 OK
    < Content-Type: application/json
    < Content-Encoding: gzip
    < [body 31 bytes, gzip -> 11 bytes]
    < {"ok":true}
  14:03:23.001  [ws w1] > text: hello
  14:03:23.020  [ws w1] < text: world
  ```

  `full` 수준의 동작 방식:
  - 요청/응답 본문이 모두 끝난 뒤에 한 번에 출력합니다. `NONE`/`NULL`/`WEBSOCKET` 본문, HEAD 요청의
    응답, 1xx/204/304 응답은 본문이 없는 것으로 보고 기다리지 않습니다. 본문이 비어 있으면 본문
    블록을 출력하지 않습니다.
  - `Content-Encoding`이 gzip/deflate이면 풀어서 보여 주고(`[body 원본 bytes, gzip -> 풀린 bytes]`),
    br, zstd 등 그 밖의 인코딩은 `[body N bytes, br-encoded]`처럼 크기만 표시합니다.
  - 텍스트(`text/*`, JSON, XML, JavaScript, `x-www-form-urlencoded`, 또는 `Content-Type`이 없고
    유효한 UTF-8인 경우)만 내용을 출력하며 앞 2048바이트까지만 보이고 나머지는
    `... (N more bytes)`로 줄입니다. 그 밖의 본문은 `[body N bytes, binary]` 한 줄입니다.
  - 본문은 프록시가 최대 1MB까지만 수집합니다(초과하면 안내 문구로 대체됨).
  - WebSocket 프레임은 프레임마다 한 줄로 즉시 출력합니다(텍스트는 앞 200자까지).
  - 중계 오류 등으로 본문이 끝내 완료되지 않으면, 60초 뒤 확보된 내용만으로
    `(incomplete)` 표시를 붙여 출력합니다.

### 4. `java -jar`로 직접 실행

`./gradlew installDist` 없이, 위 "빌드 결과물"의 `oe-proxy-0.4.0-all.jar` 하나만으로도 동일하게
동작합니다 (slf4j-simple을 포함한 모든 의존성이 이미 jar 안에 들어 있습니다):

```bash
java -Djava.net.preferIPv4Stack=true -jar build/libs/oe-proxy-0.4.0-all.jar ca ./conf
java -Djava.net.preferIPv4Stack=true -jar build/libs/oe-proxy-0.4.0-all.jar run ./conf/routes.sample.yml
```

`-Djava.net.preferIPv4Stack=true`는 `installDist`로 만든 시작 스크립트가 항상 전달하는 옵션과
동일하며, 이 CLI로 직접 실행할 때도 권장되는 JVM 옵션입니다.
