/*
 * Copyright (c) 2026, Everykill contributors
 * SPDX-License-Identifier: BSD-2-Clause
 */
package com.everykill.upload;

import com.everykill.model.KillRecord;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Kills waiting to be uploaded.
 *
 * <p>Deliberately knows nothing about HTTP. It holds records, hands out batches, and
 * takes them back when a send fails — so the batching policy can be tested without a
 * server, which matters because there isn't one yet.
 *
 * <p><b>Bounded on purpose.</b> A player who never enables upload, or plays for a
 * week with the backend down, must not accumulate an unbounded queue in memory. When
 * it is full the OLDEST records are dropped: a two-week-old kill is worth less than
 * the one that just happened, and silently growing until the client dies is worse
 * than either.
 *
 * <p>Not thread-safe by itself. Every method is called under the owner's lock — see
 * {@link UploadQueue} usage in the plugin.
 */
public class PendingKills
{
	/**
	 * Records held before the oldest start falling off.
	 *
	 * <p>10k kills at roughly 300 bytes each is about 3MB — enough for days of heavy
	 * play, small enough that a stalled backend can't eat the heap.
	 */
	public static final int MAX_PENDING = 10_000;

	/**
	 * Kills per upload. Small enough that one failure doesn't cost much, large enough
	 * that a busy session doesn't make a request per kill.
	 */
	public static final int BATCH_SIZE = 50;

	// each kill remembers which rs profile it happened on. one queue serves every
	// account that logs in on this client, and without the stamp a logout/login
	// inside the flush window sent account A's kills with account B's token.
	private static final class Entry
	{
		final KillRecord kill;
		final String profile;

		Entry(KillRecord kill, String profile)
		{
			this.kill = kill;
			this.profile = profile;
		}
	}

	private final Deque<Entry> pending = new ArrayDeque<>();

	private int dropped;

	/** Queues a kill with no account attached. Any account may send it. */
	public void add(KillRecord kill)
	{
		add(kill, null);
	}

	/** Queues a kill for one rs profile. Drops the oldest if that would overflow. */
	public void add(KillRecord kill, String profile)
	{
		while (pending.size() >= MAX_PENDING)
		{
			pending.pollFirst();
			dropped++;
		}
		pending.addLast(new Entry(kill, profile));
	}

	/**
	 * The next batch, oldest first, without removing it.
	 *
	 * <p>Peek rather than take: a batch that fails to send has to go back, and taking
	 * it first means a crash between take and failure loses the kills outright.
	 */
	public List<KillRecord> peekBatch()
	{
		return peekBatch(null, true);
	}

	/**
	 * The next batch belonging to one profile, oldest first.
	 *
	 * <p>Unstamped kills ride with whoever asks. Kills from another profile wait
	 * until that account logs in again; they are never sent under this one.
	 */
	public List<KillRecord> peekBatch(String profile)
	{
		return peekBatch(profile, false);
	}

	private List<KillRecord> peekBatch(String profile, boolean any)
	{
		final List<KillRecord> batch = new ArrayList<>(Math.min(BATCH_SIZE, pending.size()));
		for (Entry e : pending)
		{
			if (batch.size() >= BATCH_SIZE)
			{
				break;
			}
			if (any || e.profile == null || Objects.equals(e.profile, profile))
			{
				batch.add(e.kill);
			}
		}
		return batch;
	}

	/** How many queued kills this profile can send. */
	public int sizeFor(String profile)
	{
		int n = 0;
		for (Entry e : pending)
		{
			if (e.profile == null || Objects.equals(e.profile, profile))
			{
				n++;
			}
		}
		return n;
	}

	/**
	 * Removes a batch the server accepted.
	 *
	 * <p>Matches on object identity rather than position. A per-profile batch can skip
	 * over another account's kills, so what was sent is not always the head.
	 */
	public void acknowledge(List<KillRecord> sent)
	{
		final Set<KillRecord> done = Collections.newSetFromMap(new IdentityHashMap<>());
		done.addAll(sent);
		for (Iterator<Entry> it = pending.iterator(); it.hasNext(); )
		{
			if (done.contains(it.next().kill))
			{
				it.remove();
			}
		}
	}

	public int size()
	{
		return pending.size();
	}

	public boolean isEmpty()
	{
		return pending.isEmpty();
	}

	/**
	 * Kills lost to overflow this session.
	 *
	 * <p>Surfaced rather than swallowed. If the queue is shedding records the user is
	 * entitled to know their data isn't all arriving.
	 */
	public int getDropped()
	{
		return dropped;
	}

	/** Everything queued, oldest first — for persisting across a restart. */
	public List<KillRecord> snapshot()
	{
		final List<KillRecord> out = new ArrayList<>(pending.size());
		for (Entry e : pending)
		{
			out.add(e.kill);
		}
		return out;
	}

	/** Restores a persisted queue. Replaces whatever is held. */
	public void restore(List<KillRecord> kills)
	{
		pending.clear();
		for (KillRecord kill : kills)
		{
			add(kill);
		}
	}

	public void clear()
	{
		pending.clear();
	}
}
