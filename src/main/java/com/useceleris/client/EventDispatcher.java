package com.useceleris.client;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Serializes channel events onto the client's worker threads, preparing each listener snapshot
 * under the channel lock and invoking listeners without holding the lock (DEV-01).
 */
final class EventDispatcher {
  /**
   * An event, queued under the lock at the moment of the change that causes it. Its turn comes on
   * the one thread delivering the queue, which prepares it under the lock, taking the listener
   * snapshot then, and runs the returned delivery without the lock.
   */
  interface Event {
    Runnable prepare();
  } // end interface Event

  /** Delivers one event to one listener; last marks the snapshot's final listener. */
  interface Invoker<L> {
    void invoke(L listener, boolean last);
  } // end interface Invoker

  private final ReentrantLock lock;
  private final Executor executor;
  private final ListenerSet<Consumer<RuntimeException>> errorListeners;

  @GuardedBy("lock")
  private final ArrayDeque<Event> events = new ArrayDeque<>();

  @GuardedBy("lock")
  private boolean draining;

  EventDispatcher(
      ReentrantLock lock,
      Executor executor,
      ListenerSet<Consumer<RuntimeException>> errorListeners) {
    this.lock = lock;
    this.executor = executor;
    this.errorListeners = errorListeners;
  } // end constructor EventDispatcher

  @GuardedBy("lock")
  void enqueue(Event event) {
    events.add(event);
  } // end method enqueue

  /**
   * Queues delivery of one event to the listeners registered when its turn comes. The caller holds
   * the lock. A listener that throws is reported through the error listeners; an error listener
   * that throws is not, since that would report into the delivery that failed.
   */
  @GuardedBy("lock")
  <L> void queueEvent(ListenerSet<L> set, Invoker<L> invoker) {
    events.add(eventFor(set, invoker));
  } // end method queueEvent

  /** Starts delivering queued events unless a thread is already delivering them. */
  void dispatch() {
    lock.lock();

    try {
      if (draining || events.isEmpty()) {
        return;
      }

      draining = true;
    } finally {
      lock.unlock();
    }

    executor.execute(this::drain);
  } // end method dispatch

  private <L> Event eventFor(ListenerSet<L> set, Invoker<L> invoker) {
    boolean reportFailures = set != errorListeners;

    return () -> {
      List<ListenerSet.Entry<L>> entries = set.snapshot();

      return () -> deliverEntries(entries, invoker, reportFailures);
    };
  } // end method eventFor

  private <L> void deliverEntries(
      List<ListenerSet.Entry<L>> entries, Invoker<L> invoker, boolean reportFailures) {
    for (int index = 0; index < entries.size(); index++) {
      ListenerSet.Entry<L> entry = entries.get(index);

      if (entry.removed) {
        continue;
      }

      boolean last = index == entries.size() - 1;

      try {
        invoker.invoke(entry.listener, last);
      } catch (VirtualMachineError failure) {
        throw failure;
      } catch (Throwable failure) {
        if (reportFailures) {
          reportListenerFailure();
        }
      }
    }
  } // end method deliverEntries

  /** Reports a listener that threw, ahead of events already queued. */
  private void reportListenerFailure() {
    CelerisException failure =
        new CelerisException(
            ErrorCode.TRANSPORT,
            "A listener callback threw; the channel caught the error and kept running.");

    lock.lock();

    try {
      events.addFirst(eventFor(errorListeners, (listener, last) -> listener.accept(failure)));
    } finally {
      lock.unlock();
    }
  } // end method reportListenerFailure

  private void drain() {
    lock.lock();

    try {
      while (true) {
        Event event = events.poll();

        if (event == null) {
          draining = false;

          return;
        }

        Runnable delivery = event.prepare();
        lock.unlock();

        try {
          delivery.run();
        } finally {
          lock.lock();
        }
      }
    } catch (Throwable failure) {
      draining = false;

      if (!events.isEmpty()) {
        draining = true;
        executor.execute(this::drain);
      }

      throw failure;
    } finally {
      lock.unlock();
    }
  } // end method drain
} // end class EventDispatcher
