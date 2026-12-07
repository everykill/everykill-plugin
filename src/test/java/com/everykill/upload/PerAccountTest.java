/*
 * Copyright (c) 2026, Everykill contributors
 * SPDX-License-Identifier: BSD-2-Clause
 */
package com.everykill.upload;

import com.everykill.model.Confidence;
import com.everykill.model.DeathSignal;
import com.everykill.model.KillRecord;
import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Two accounts on one client, one after the other. Reported as kills from both
 * landing on one Everykill account.
 */
public class PerAccountTest
{
	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	private static final String HOST = "api.everykill.com";

	/** One RuneLite client: the logged-in profile changes under it. */
	private static class Client implements SyncedStore
	{
		final Map<String, Map<String, String>> byProfile = new HashMap<>();
		String profile;

		@Override
		public boolean available()
		{
			return profile != null;
		}

		@Override
		public String profileKey()
		{
			return profile;
		}

		@Override
		public String get(String key)
		{
			return profile == null ? null : byProfile.computeIfAbsent(profile, k -> new HashMap<>()).get(key);
		}

		@Override
		public void put(String key, String value)
		{
			if (profile != null)
			{
				byProfile.computeIfAbsent(profile, k -> new HashMap<>()).put(key, value);
			}
		}

		@Override
		public void remove(String key)
		{
			if (profile != null)
			{
				byProfile.computeIfAbsent(profile, k -> new HashMap<>()).remove(key);
			}
		}
	}

	private static KillRecord kill(String id)
	{
		return new KillRecord(id, 7271, "Cyclops", 56, 6556,
			Confidence.UNCONTESTED, DeathSignal.OBSERVED, 75, 0, 9, 7, 17,
			System.currentTimeMillis());
	}

	private Path file() throws IOException
	{
		return folder.newFolder().toPath().resolve("identity.properties");
	}

	@Test
	public void nothingLoadsAtTheLoginScreen() throws IOException
	{
		// the original bug: first flush at the login screen loaded the per-machine
		// id and never looked again.
		final Client c = new Client();
		final UploadIdentity id = new UploadIdentity(file(), c);
		Assert.assertFalse(id.needsLoad());

		c.profile = "rsprofile.aaaa";
		Assert.assertTrue(id.needsLoad());
		id.load(HOST);
		Assert.assertFalse(id.needsLoad());
		Assert.assertEquals("rsprofile.aaaa", id.loadedProfile());
	}

	@Test
	public void switchingAccountsSwitchesIdentity() throws IOException
	{
		final Client c = new Client();
		final UploadIdentity id = new UploadIdentity(file(), c);

		c.profile = "rsprofile.main";
		id.load(HOST);
		final String main = id.getClientId();
		id.save("token-main", null, HOST);

		c.profile = null;
		Assert.assertFalse("logged out is not a reason to reload", id.needsLoad());

		c.profile = "rsprofile.uim";
		Assert.assertTrue("a different account must reload", id.needsLoad());
		id.load(HOST);
		final String uim = id.getClientId();
		Assert.assertNotEquals("two accounts on one client must be two identities", main, uim);
		Assert.assertNull("never send the uim's kills on the main's token", id.getToken());
		id.save("token-uim", null, HOST);

		c.profile = "rsprofile.main";
		id.load(HOST);
		Assert.assertEquals("back on the main, back on the main's identity", main, id.getClientId());
	}

	@Test
	public void legacyFileStaysWithTheFirstAccountAfterUpdate() throws IOException
	{
		// what every existing install looks like: registered at the login screen, so
		// no per-profile id anywhere, and claimedBy = its own id because save()
		// always wrote that. reading that as "someone else's" would orphan everyone.
		final Path path = file();
		Files.createDirectories(path.getParent());
		Files.write(path, ("clientId=e918fe648dd5491486c3ccc581cd2d40\n"
			+ "claimedBy=e918fe648dd5491486c3ccc581cd2d40\n"
			+ "token=old-token\nhost=" + HOST + "\n").getBytes());

		final Client c = new Client();
		final UploadIdentity id = new UploadIdentity(path, c);
		c.profile = "rsprofile.main";
		id.load(HOST);
		Assert.assertEquals("e918fe648dd5491486c3ccc581cd2d40", id.getClientId());
		Assert.assertEquals("old-token", id.getToken());

		// the second account on that pc gets its own from here on.
		c.profile = "rsprofile.alt";
		id.load(HOST);
		Assert.assertNotEquals("e918fe648dd5491486c3ccc581cd2d40", id.getClientId());

		// and a fresh client for the first account still finds its history.
		final Client restart = new Client();
		restart.byProfile.putAll(c.byProfile);
		restart.profile = "rsprofile.main";
		final UploadIdentity again = new UploadIdentity(path, restart);
		again.load(HOST);
		Assert.assertEquals("e918fe648dd5491486c3ccc581cd2d40", again.getClientId());
	}

	@Test
	public void mergedPcWithTheIdMirroredOnBothAccountsSplits() throws IOException
	{
		// old builds mirrored the shared id into every profile that saved while
		// logged in, so on a pc that already merged both accounts carry it.
		final String shared = "e918fe648dd5491486c3ccc581cd2d40";
		final Path path = file();
		Files.createDirectories(path.getParent());
		Files.write(path, ("clientId=" + shared + "\nclaimedBy=" + shared
			+ "\ntoken=old-token\nhost=" + HOST + "\n").getBytes());

		final Client c = new Client();
		c.profile = "rsprofile.main";
		c.put("uploadClientId", shared);
		c.profile = "rsprofile.alt";
		c.put("uploadClientId", shared);

		c.profile = "rsprofile.main";
		final UploadIdentity id = new UploadIdentity(path, c);
		id.load(HOST);
		Assert.assertEquals("first in keeps the history", shared, id.getClientId());
		Assert.assertEquals("old-token", id.getToken());
		id.save("token-main", null, HOST);

		c.profile = "rsprofile.alt";
		id.load(HOST);
		Assert.assertNotEquals("alt must stop riding the main's id", shared, id.getClientId());
		Assert.assertNull(id.getToken());
		final String alt = id.getClientId();
		id.save("token-alt", null, HOST);

		c.profile = "rsprofile.main";
		id.load(HOST);
		Assert.assertEquals(shared, id.getClientId());

		c.profile = "rsprofile.alt";
		id.load(HOST);
		Assert.assertEquals("alt keeps its new id across relogs", alt, id.getClientId());
	}

	@Test
	public void saveKeepsTheSaltSoTheClaimStillMatches() throws IOException
	{
		final Path path = file();
		final Client c = new Client();
		c.profile = "rsprofile.main";
		final UploadIdentity id = new UploadIdentity(path, c);
		id.load(HOST);
		final String tag = id.accountTag();
		id.save("t", "AAAA-BBBB-CCCC-DDDD", HOST);

		final Properties props = new Properties();
		try (Reader r = Files.newBufferedReader(path))
		{
			props.load(r);
		}
		Assert.assertNotNull("salt must survive a save", props.getProperty("accountSalt"));
		Assert.assertEquals(tag, props.getProperty("claimedFor"));

		final UploadIdentity reloaded = new UploadIdentity(path, c);
		reloaded.load(HOST);
		Assert.assertEquals("same account, same tag across restarts", tag, reloaded.accountTag());
	}

	@Test
	public void queuedKillsOnlyGoOutUnderTheirOwnAccount()
	{
		final PendingKills q = new PendingKills();
		final KillRecord a1 = kill("a1");
		final KillRecord b1 = kill("b1");
		final KillRecord a2 = kill("a2");
		final KillRecord old = kill("legacy");
		q.add(a1, "rsprofile.a");
		q.add(b1, "rsprofile.b");
		q.add(a2, "rsprofile.a");
		q.add(old);

		final List<KillRecord> forB = q.peekBatch("rsprofile.b");
		Assert.assertTrue(forB.contains(b1));
		Assert.assertFalse("a's kills must never ride b's token", forB.contains(a1));
		Assert.assertFalse(forB.contains(a2));

		final List<KillRecord> forA = q.peekBatch("rsprofile.a");
		Assert.assertEquals(3, forA.size());
		Assert.assertFalse(forA.contains(b1));

		// a's batch skipped over b's kill. acking it must not take b's with it.
		q.acknowledge(forA);
		Assert.assertEquals(1, q.size());
		Assert.assertEquals(1, q.sizeFor("rsprofile.b"));
		Assert.assertEquals(0, q.sizeFor("rsprofile.a"));
		Assert.assertSame(b1, q.peekBatch("rsprofile.b").get(0));
	}
}
