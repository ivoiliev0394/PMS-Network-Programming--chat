package labnet.client;

import java.util.*;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/** Bounded FIFO per class. Interactive work may overtake independent file parts, but file work is not starved. */
public final class PriorityOutbox extends AbstractQueue<Runnable> implements BlockingQueue<Runnable> {
    private static final int INTERACTIVE_BURST=4;
    private final int capacity;
    private final ArrayDeque<Runnable> interactive=new ArrayDeque<>(),bulk=new ArrayDeque<>();
    private final ReentrantLock lock=new ReentrantLock();
    private final Condition notEmpty=lock.newCondition(),notFull=lock.newCondition();
    private int burst;
    private record Bulk(Runnable task) implements Runnable {
        /** Runs the underlying task marked as bulk traffic. */
        @Override public void run(){task.run();} }
    /** Wraps task so the queue recognizes it as bulk work. */
    public static Runnable bulk(Runnable task){return new Bulk(Objects.requireNonNull(task));}
    /** Creates two priority lanes sharing one positive capacity limit. */
    public PriorityOutbox(int capacity){if(capacity<=0)throw new IllegalArgumentException("capacity");this.capacity=capacity;}
    /** Counts queued tasks across both lanes while the lock is held. */
    private int count(){return interactive.size()+bulk.size();}
    /** Appends task to its lane and signals a waiting consumer. */
    private void insert(Runnable task){(task instanceof Bulk?bulk:interactive).addLast(task);notEmpty.signal();}
    /** Selects the lane to serve next, limiting interactive bursts when bulk work is waiting. */
    private ArrayDeque<Runnable> next(){return interactive.isEmpty()||(!bulk.isEmpty()&&burst>=INTERACTIVE_BURST)?bulk:interactive;}
    /** Removes the next task, updates burst accounting and signals available capacity. */
    private Runnable extract(){var queue=next();Runnable task=queue.pollFirst();if(task!=null){if(queue==bulk)burst=0;else burst=Math.min(INTERACTIVE_BURST,burst+1);notFull.signal();}return task;}
    /** Queues task immediately or returns false if the shared capacity is exhausted. */
    @Override public boolean offer(Runnable task){Objects.requireNonNull(task);lock.lock();try{if(count()==capacity)return false;insert(task);return true;}finally{lock.unlock();}}
    /** Waits for capacity before inserting task, responding to interruption. */
    @Override public void put(Runnable task)throws InterruptedException{Objects.requireNonNull(task);lock.lockInterruptibly();try{while(count()==capacity)notFull.await();insert(task);}finally{lock.unlock();}}
    /** Waits up to timeout in the supplied unit for space to insert task. */
    @Override public boolean offer(Runnable task,long timeout,TimeUnit unit)throws InterruptedException{Objects.requireNonNull(task);long nanos=unit.toNanos(timeout);lock.lockInterruptibly();try{while(count()==capacity){if(nanos<=0)return false;nanos=notFull.awaitNanos(nanos);}insert(task);return true;}finally{lock.unlock();}}
    /** Removes the next eligible task or returns null when empty. */
    @Override public Runnable poll(){lock.lock();try{return extract();}finally{lock.unlock();}}
    /** Waits interruptibly for a task and removes it according to the priority policy. */
    @Override public Runnable take()throws InterruptedException{lock.lockInterruptibly();try{while(count()==0)notEmpty.await();return extract();}finally{lock.unlock();}}
    /** Waits up to timeout in the supplied unit for a task, returning null on expiry. */
    @Override public Runnable poll(long timeout,TimeUnit unit)throws InterruptedException{long nanos=unit.toNanos(timeout);lock.lockInterruptibly();try{while(count()==0){if(nanos<=0)return null;nanos=notEmpty.awaitNanos(nanos);}return extract();}finally{lock.unlock();}}
    /** Returns the next eligible task without removing it. */
    @Override public Runnable peek(){lock.lock();try{return next().peekFirst();}finally{lock.unlock();}}
    /** Returns the combined size of both lanes under the queue lock. */
    @Override public int size(){lock.lock();try{return count();}finally{lock.unlock();}}
    /** Reports how many more tasks fit across both lanes. */
    @Override public int remainingCapacity(){lock.lock();try{return capacity-count();}finally{lock.unlock();}}
    /** Removes one occurrence of task and signals capacity when successful. */
    @Override public boolean remove(Object task){lock.lock();try{boolean changed=interactive.removeFirstOccurrence(task)||bulk.removeFirstOccurrence(task);if(changed)notFull.signal();return changed;}finally{lock.unlock();}}
    /** Checks both lanes for task under the queue lock. */
    @Override public boolean contains(Object task){lock.lock();try{return interactive.contains(task)||bulk.contains(task);}finally{lock.unlock();}}
    /** Empties both lanes, resets burst accounting and wakes blocked producers. */
    @Override public void clear(){lock.lock();try{interactive.clear();bulk.clear();burst=0;notFull.signalAll();}finally{lock.unlock();}}
    /** Moves all available tasks into target in scheduling order. */
    @Override public int drainTo(Collection<? super Runnable> target){return drainTo(target,Integer.MAX_VALUE);}
    /** Moves at most max tasks to target and returns the number transferred. */
    @Override public int drainTo(Collection<? super Runnable> target,int max){Objects.requireNonNull(target);if(target==this)throw new IllegalArgumentException("self");lock.lock();try{int n=0;while(n<max&&count()>0){target.add(next().peekFirst());extract();n++;}return n;}finally{lock.unlock();}}
    /** Iterates over a snapshot while directing removal to the live queue. */
    @Override public Iterator<Runnable> iterator(){lock.lock();try{var snapshot=new ArrayList<Runnable>(count());snapshot.addAll(interactive);snapshot.addAll(bulk);var it=snapshot.iterator();return new Iterator<>(){Runnable last;
                /** Checks whether the snapshot has another task. */
                public boolean hasNext(){return it.hasNext();}
                /** Remembers and returns the next task in the snapshot. */
                public Runnable next(){last=it.next();return last;}
                /** Removes the last returned task from the live queue. */
                public void remove(){if(last==null)throw new IllegalStateException();PriorityOutbox.this.remove(last);last=null;}};}finally{lock.unlock();}}
}
