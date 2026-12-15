package udmi.util;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * Unit tests for CatchingScheduledThreadPoolExecutor.
 */
public class CatchingScheduledThreadPoolExecutorTest {

  private Logger logger;
  private ListAppender<ILoggingEvent> appender;
  private CatchingScheduledThreadPoolExecutor executor;

  /**
   * Attaches an in-memory log appender before each test.
   */
  @Before
  public void setUp() {
    logger = (Logger) CatchingScheduledThreadPoolExecutor.LOG;
    appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
  }

  /**
   * Shuts down the executor and detaches the log appender after each test.
   */
  @After
  public void tearDown() throws InterruptedException {
    if (executor != null) {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(5, SECONDS));
    }
    logger.detachAppender(appender);
    appender.stop();
  }

  @Test
  public void testCancelledFutureDoesNotLogError() {
    executor = new CatchingScheduledThreadPoolExecutor(1);
    FutureTask<Void> future = new FutureTask<>(() -> null);
    assertTrue(future.cancel(false));

    executor.afterExecute(future, null);

    assertTrue("Expected no log events for cancelled future, got: " + appender.list,
        appender.list.isEmpty());
  }

  @Test
  public void testCancelledPeriodicTaskDoesNotLogError() throws InterruptedException {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch cancelled = new CountDownLatch(1);
    CountDownLatch afterExecuteDone = new CountDownLatch(1);
    executor = new CatchingScheduledThreadPoolExecutor(1) {
      @Override
      protected void afterExecute(Runnable r, Throwable t) {
        super.afterExecute(r, t);
        afterExecuteDone.countDown();
      }
    };

    ScheduledFuture<?> scheduled = executor.scheduleAtFixedRate(() -> {
      started.countDown();
      try {
        assertTrue(cancelled.await(5, SECONDS));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }, 0, 100, MILLISECONDS);

    assertTrue(started.await(5, SECONDS));
    assertTrue(scheduled.cancel(false));
    cancelled.countDown();
    assertTrue(afterExecuteDone.await(5, SECONDS));

    assertTrue("Expected no log events for cancelled periodic task, got: " + appender.list,
        appender.list.isEmpty());
  }

  @Test
  public void testCancelledBeforeGetRaceDoesNotLogError() {
    executor = new CatchingScheduledThreadPoolExecutor(1);
    FutureTask<Void> racyFuture = new FutureTask<>(() -> null) {
      @Override
      public boolean isDone() {
        return true;
      }

      @Override
      public boolean isCancelled() {
        return false;
      }

      @Override
      public Void get() {
        throw new CancellationException("cancelled concurrently");
      }
    };

    executor.afterExecute(racyFuture, null);

    assertTrue("Expected no log events on cancellation race, got: " + appender.list,
        appender.list.isEmpty());
  }

  @Test
  public void testFailedScheduledTaskLogsCauseAsError() throws InterruptedException {
    CountDownLatch afterExecuteDone = new CountDownLatch(1);
    executor = new CatchingScheduledThreadPoolExecutor(1) {
      @Override
      protected void afterExecute(Runnable r, Throwable t) {
        super.afterExecute(r, t);
        afterExecuteDone.countDown();
      }
    };

    executor.submit(() -> {
      throw new IllegalStateException("scheduled boom");
    });

    assertTrue(afterExecuteDone.await(5, SECONDS));
    assertEquals(1, appender.list.size());
    ILoggingEvent event = appender.list.get(0);
    assertEquals(Level.ERROR, event.getLevel());
    assertEquals("Exception during scheduled execution", event.getMessage());
    assertEquals(IllegalStateException.class.getName(), event.getThrowableProxy().getClassName());
    assertEquals("scheduled boom", event.getThrowableProxy().getMessage());
  }

  @Test
  public void testDirectThrowableLogsAsError() {
    executor = new CatchingScheduledThreadPoolExecutor(1);

    executor.afterExecute(() -> {}, new RuntimeException("direct boom"));

    assertEquals(1, appender.list.size());
    ILoggingEvent event = appender.list.get(0);
    assertEquals(Level.ERROR, event.getLevel());
    assertEquals("Exception during scheduled execution", event.getMessage());
    assertEquals(RuntimeException.class.getName(), event.getThrowableProxy().getClassName());
    assertEquals("direct boom", event.getThrowableProxy().getMessage());
  }

  @Test
  public void testInterruptedExceptionRestoresInterruptAndDoesNotLogError() {
    executor = new CatchingScheduledThreadPoolExecutor(1);
    FutureTask<Void> interruptedFuture = new FutureTask<>(() -> null) {
      @Override
      public boolean isDone() {
        return true;
      }

      @Override
      public boolean isCancelled() {
        return false;
      }

      @Override
      public Void get() throws InterruptedException {
        throw new InterruptedException("interrupted");
      }
    };

    try {
      executor.afterExecute(interruptedFuture, null);
      assertTrue(Thread.currentThread().isInterrupted());
    } finally {
      Thread.interrupted();
    }

    assertTrue("Expected no log events on InterruptedException, got: " + appender.list,
        appender.list.isEmpty());
  }

  @Test
  public void testSuccessfulTaskDoesNotLogError() throws InterruptedException {
    CountDownLatch afterExecuteDone = new CountDownLatch(1);
    executor = new CatchingScheduledThreadPoolExecutor(1) {
      @Override
      protected void afterExecute(Runnable r, Throwable t) {
        super.afterExecute(r, t);
        afterExecuteDone.countDown();
      }
    };

    executor.submit(() -> {});

    assertTrue(afterExecuteDone.await(5, SECONDS));
    assertTrue("Expected no log events for successful task, got: " + appender.list,
        appender.list.isEmpty());
  }
}
