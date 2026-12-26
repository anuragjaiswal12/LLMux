package dev.llmux.chat;

import java.util.concurrent.Future;

/**
 * Lets the timeout and disconnect callbacks stop a stream's thread, but never once it has
 * started billing: an interrupt during the Redis settle would make it fail, and a retry
 * could charge twice. One per stream.
 */
public class StreamStopper {

    private Future<?> task;
    private boolean billing;
    private boolean timedOut;

    synchronized void attach(Future<?> task){
        this.task = task;
    }

    /** From the timeout and disconnect callbacks: interrupts the blocked read, unless billing has begun. */
    synchronized void stop(){
        if(task != null && !billing){
            task.cancel(true);
        }
    }

    /** From the stream thread, once, right before billing. After this, stop() does nothing. */
    void startBilling(){
        synchronized(this){
            billing = true;
        }
        // An interrupt that arrived before this point is still set (the JDK HTTP client even sets it
        // again when it throws). Clear it, or Lettuce's blocking calls throw during the settle.
        Thread.interrupted();
    }

    /** From the stream's deadline: same as stop(), but remembers why, for the client's error event. */
    synchronized void timeOut(){
        timedOut = true;
        stop();
    }

    synchronized boolean wasTimedOut(){
        return timedOut;
    }
}
