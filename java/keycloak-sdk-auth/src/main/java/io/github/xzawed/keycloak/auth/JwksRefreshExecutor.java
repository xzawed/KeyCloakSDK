package io.github.xzawed.keycloak.auth;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

// JWKS refresh-ahead 의 백그라운드 조회가 도는 프로세스 하나의 executor. Nimbus 기본값(JWKSourceBuilder 가 refresh-ahead 마다
// Executors.newSingleThreadExecutor())은 검증기마다 비데몬 스레드 하나를 만들고 닫지 않는다 — 검증기 20개면 스레드 20개가 남고
// JVM 종료가 늦어진다(JwksRefreshAheadThreadTest). 이 풀은 처음 쓰일 때 만들어지고(holder), 스레드는 데몬이며 이름은
// keycloak-sdk-jwks-refresh-<n>, 놀면 KEEP_ALIVE_SECONDS 뒤 사라진다(코어 스레드도 — allowCoreThreadTimeOut). 큐는 무한이지만
// Nimbus 가 원천마다 lazyLock.tryLock 으로 진행 중인 refresh-ahead 를 하나로 묶어 대기 작업은 검증기 수를 넘지 않는다 —
// 상한 큐를 두면 거부(RejectedExecutionException)가 검증 호출로 새어 나온다. ⚠️ 공유 풀이므로 Nimbus 에는
// shutdownExecutorOnClose=false 로 넘긴다(원천 하나를 닫는 것이 다른 검증기의 refresh 를 끊으면 안 된다).
final class JwksRefreshExecutor {
  static final int MAX_THREADS = 4;
  static final long KEEP_ALIVE_SECONDS = 60;

  private JwksRefreshExecutor() {}

  private static final class Holder {
    static final ThreadPoolExecutor POOL = create();
  }

  static ThreadPoolExecutor shared() {
    return Holder.POOL;
  }

  private static ThreadPoolExecutor create() {
    AtomicInteger seq = new AtomicInteger();
    ThreadFactory factory = r -> {
      Thread t = new Thread(r, "keycloak-sdk-jwks-refresh-" + seq.incrementAndGet());
      t.setDaemon(true);
      return t;
    };
    ThreadPoolExecutor pool = new ThreadPoolExecutor(MAX_THREADS, MAX_THREADS, KEEP_ALIVE_SECONDS, TimeUnit.SECONDS,
        new LinkedBlockingQueue<>(), factory);
    pool.allowCoreThreadTimeOut(true);
    return pool;
  }
}
