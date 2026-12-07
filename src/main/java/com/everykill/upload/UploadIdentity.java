/*
 * Copyright (c) 2026, Everykill contributors
 * SPDX-License-Identifier: BSD-2-Clause
 */
package com.everykill.upload;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Properties;
import lombok.extern.slf4j.Slf4j;
import com.everykill.EverykillConfig;
import javax.inject.Inject;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.RuneLite;

/**
 * This install's upload identity: a random client id, and the token it earned.
 *
 * <p><b>The RSN never leaves the client.</b> The original plan was a salted hash of the
 * account computed here, and the server was right to reject it: the plugin is open source, so
 * the salt ships in a public jar, and a public salt is not a salt. RSNs are not secret
 * and there are not many — anyone could pull names off the hiscores, hash them with the
 * published salt and reverse the whole database.
 *
 * <p>So identity runs the other way. We generate 128 random bits that mean nothing on
 * their own, trade them for a bearer token, and the server never learns who we are.
 *
 * <p><b>The cost, stated plainly:</b> with no RSN on file, losing this file orphans that
 * player's history permanently. The recovery code is the only way back, it is minted
 * exactly once, and the panel has to say so.
 */
@Slf4j
public class UploadIdentity
{
	private static final String DIR = "everykill-plugin";
	private static final String FILE = "identity.properties";

	// written into the shared file once a profile adopts its id, so a second game
	// account on the same machine knows the id is taken and mints its own.
	private static final String KEY_CLAIMED = "claimedBy";
	// salted tag of the rs profile that owns the file. see AccountTag.
	private static final String KEY_CLAIMED_FOR = "claimedFor";
	/**
	 * Install-local salt for the account tag. Generated once, never uploaded -
	 * it is the only thing stopping the tag from being a reversible account id.
	 */
	private static final String KEY_SALT = "accountSalt";

	private static final String KEY_CLIENT_ID = "clientId";
	private static final String KEY_TOKEN = "token";

	// held on disk until the user says they've written it down. it is minted exactly
	// once by the server, so a client restart before they copy it would otherwise lose
	// the only way back into their history - forever, with no rsn on file.
	private static final String KEY_RECOVERY = "recoveryCode";

	/** Which server minted the token and code below. */
	private static final String KEY_HOST = "host";

	/** Synced by RuneLite with the rest of the RS profile config. */
	private static final String CONFIG_KEY = "uploadClientId";

	private final Path path;

	/**
	 * RuneLite's own config, which syncs to the user's RuneLite account.
	 *
	 * <p>The client id is mirrored here so a reinstall recovers silently. Nobody reads
	 * a recovery code they were shown once and did not need yet, and losing the local
	 * file is the common case — new computer, fresh install, wiped .runelite. The
	 * ledger already rides this sync; the identity did not, which meant your kills
	 * came back and your account did not.
	 *
	 * <p>Null when RuneLite has no profile yet (before login), which is why the local
	 * file remains the source of truth and this is a mirror rather than a move.
	 */
	private final SyncedStore synced;

	private String clientId;
	private String token;
	private String recoveryCode;

	private String salt;

	private String host;

	// the rs profile this identity was loaded for. null = loaded before login or
	// with no synced store, i.e. not tied to any account yet.
	private String loadedFor;

	@Inject
	public UploadIdentity(ConfigManager configManager)
	{
		this(RuneLite.RUNELITE_DIR.toPath().resolve(DIR).resolve(FILE),
			new SyncedStore()
			{
				@Override
				public String profileKey()
				{
					return configManager.getRSProfileKey();
				}

				@Override
				public boolean available()
				{
					// null until the player logs in. this is the whole signal:
					// without it we cannot tell "another account owns the
					// shared file" from "nobody has logged in yet".
					return configManager.getRSProfileKey() != null;
				}

				@Override
				public String get(String key)
				{
					return configManager.getRSProfileConfiguration(EverykillConfig.GROUP, key);
				}

				@Override
				public void put(String key, String value)
				{
					configManager.setRSProfileConfiguration(EverykillConfig.GROUP, key, value);
				}

				@Override
				public void remove(String key)
				{
					configManager.unsetRSProfileConfiguration(EverykillConfig.GROUP, key);
				}
			});
	}

	UploadIdentity(Path path)
	{
		this(path, null);
	}

	UploadIdentity(Path path, SyncedStore synced)
	{
		this.path = path;
		this.synced = synced;
	}

	/**
	 * Reads the stored identity, minting a client id on first run.
	 *
	 * <p>Blocking disk IO — call it off the client thread. A fresh client id is NOT
	 * written here; it is written once a token comes back, so a failed registration
	 * cannot burn an id and orphan a history that never existed.
	 */
	/** Loads with no host check — for callers that don't know where they'll talk. */
	public synchronized void load()
	{
		load(null);
	}

	/**
	 * Loads the identity, discarding anything a different server issued.
	 *
	 * @param currentHost host we are about to talk to, or null to skip the check
	 */
	public synchronized void load(String currentHost)
	{
		// two clients launched together both read an unclaimed file and both adopt
		// it. an os lock on a sidecar file makes read-check-claim one step across
		// processes. best effort: no lock is the old behaviour, not a crash.
		final Path lockPath = path.resolveSibling(FILE + ".lock");
		try
		{
			Files.createDirectories(path.getParent());
			try (FileChannel ch = FileChannel.open(lockPath,
				StandardOpenOption.CREATE, StandardOpenOption.WRITE);
				FileLock ignored = ch.lock())
			{
				loadLocked(currentHost);
				return;
			}
		}
		catch (IOException | OverlappingFileLockException e)
		{
			log.debug("everykill: could not lock the identity file, loading without it", e);
		}
		loadLocked(currentHost);
	}

	private void loadLocked(String currentHost)
	{
		loadedFor = synced != null && synced.available() ? synced.profileKey() : null;

		final Properties props = new Properties();

		if (Files.exists(path))
		{
			try
			{
				props.load(Files.newBufferedReader(path, StandardCharsets.UTF_8));
			}
			catch (IOException e)
			{
				log.warn("everykill: could not read upload identity, starting fresh", e);
			}
		}

		clientId = props.getProperty(KEY_CLIENT_ID);
		token = props.getProperty(KEY_TOKEN);
		recoveryCode = props.getProperty(KEY_RECOVERY);
		host = props.getProperty(KEY_HOST);
		salt = props.getProperty(KEY_SALT);

		// a token and a recovery code belong to the server that minted them. pointing
		// the plugin somewhere else makes both meaningless - production answers
		// "Token not recognised." to a dev server's token, and a recovery code from
		// the wrong server is worse than none, because the panel calls it the only way
		// back to your history.
		//
		// the CLIENT ID stays. it is a random local identifier, not the server's
		// property; each server derives its own account from hash(id + its own salt).
		// keeping it is the whole reason a reinstall finds its history again.
		if (host != null && currentHost != null && !host.equals(currentHost))
		{
			log.debug("everykill: identity was issued by {}, now talking to {} - "
				+ "dropping the token and recovery code, keeping the client id",
				host, currentHost);
			token = null;
			recoveryCode = null;
			host = null;
		}

		// ---------------------------------------------------------------------------
		// the per-profile id wins over the file.
		//
		// the file lives in RUNELITE_DIR, which is per MACHINE, so every game account
		// on this computer reads the same one. the ledger has always been per profile,
		// so two accounts kept correct separate kill counts and uploaded them as the
		// same person - one Everykill account, both players' kills, and the display
		// name flipping to whoever published last.
		//
		// the synced store is per profile. it was already here for reinstall recovery,
		// but only read when the file had no id, which on any existing install is
		// never. reading it FIRST is most of the fix.
		// no synced store means no way to tell one profile from another, so every
		// branch below would be a guess. use the file exactly as it is - the behaviour
		// before any of this existed.
		final String profileId = syncedClientId();
		// a store that cannot see a profile yet cannot answer any of the
		// questions below. before login every branch is a guess, and the
		// guess that shipped minted a new identity on every launch.
		final boolean canSeeProfiles = synced != null && synced.available();
		if (canSeeProfiles && profileId != null && !profileId.equals(clientId))
		{
			// this profile has its own identity. the file belongs to another account.
			clientId = profileId;
			token = null;
			recoveryCode = null;
			host = null;
		}
		else if (canSeeProfiles && profileId != null && profileId.equals(clientId))
		{
			// older builds mirrored the file's id into whichever profile was logged
			// in when it saved, so a merged pc can have the same id on both
			// accounts. the claim breaks the tie, same rule as the branch below.
			final String claimedFor = props.getProperty(KEY_CLAIMED_FOR);
			if (claimedFor == null)
			{
				claimFile(props);
			}
			else if (!claimedFor.equals(myTag()))
			{
				log.debug("everykill: this profile only had a stale copy of another account's id");
				synced.remove(CONFIG_KEY);
				clientId = null;
				token = null;
				recoveryCode = null;
				host = null;
			}
		}
		else if (canSeeProfiles && clientId != null && clientId.length() == 32
			&& profileId == null)
		{
			// an id in the file and nothing for this profile: either an existing
			// single-account user updating, or a second account on that user's
			// machine. the claim says which.
			//
			// claimedBy only ever held the client id itself, and every register
			// wrote it, so on a real install it says nothing about WHICH account
			// owns the file. old installs registered at the login screen too, so
			// none of them have a per-profile id either - read as "claimed" they'd
			// all lose their history on update. the claim that counts now is
			// claimedFor, the salted tag of the profile. no claimedFor = legacy
			// file, and the first account to log in after the update keeps it.
			final String claimedFor = props.getProperty(KEY_CLAIMED_FOR);
			final String mine = myTag();
			if (claimedFor == null || claimedFor.equals(mine))
			{
				log.debug("everykill: adopting the shared identity for this profile");
				mirrorToConfig();
				claimFile(props);
			}
			else
			{
				// another account owns it. minting fresh is what stops two
				// accounts stacking onto one leaderboard row.
				log.debug("everykill: shared identity is claimed, minting a new one");
				clientId = null;
				token = null;
				recoveryCode = null;
				host = null;
			}
		}

		if (clientId == null || clientId.length() != 32)
		{
			// nothing local. before minting a new id - which orphans any history the
			// server holds - ask RuneLite's synced config, because a reinstall is the
			// exact case this exists for.
			final String synced = syncedClientId();
			if (synced != null)
			{
				clientId = synced;
				token = null;
				log.debug("everykill: recovered client id from RuneLite config sync");
			}
			else
			{
				clientId = newClientId();
				token = null;
			}
		}

		mirrorToConfig();
	}

	private String syncedClientId()
	{
		if (synced == null)
		{
			return null;
		}

		final String value = synced.get(CONFIG_KEY);
		return value != null && value.length() == 32 ? value : null;
	}

	/**
	 * Writes the id into synced config. The TOKEN is deliberately not mirrored.
	 *
	 * <p>The id identifies an account; the token authenticates as it. Syncing the id
	 * lets a reinstall re-register into the same history — register is idempotent, so
	 * it just issues a fresh token. Syncing the credential as well would put a live
	 * bearer token in someone else's storage for no gain.
	 */
	private void mirrorToConfig()
	{
		if (synced == null || clientId == null)
		{
			return;
		}

		if (!clientId.equals(syncedClientId()))
		{
			synced.put(CONFIG_KEY, clientId);
		}
	}

	/**
	 * Marks the shared file as belonging to one profile.
	 *
	 * <p>The file is per machine; the ledger and the identity are per game account.
	 * Without a claim, every account on the PC would adopt the same id and keep
	 * stacking onto one leaderboard row — the bug this whole path exists to stop.
	 *
	 * <p>Best effort. If the write fails the worst case is a second account adopting
	 * the id too, which is exactly today's behaviour, so a failure here cannot make
	 * anything worse than it already was.
	 */
	private void claimFile(Properties props)
	{
		if (clientId == null)
		{
			return;
		}
		try
		{
			props.setProperty(KEY_CLAIMED, clientId);
			final String tag = myTag();
			if (tag != null)
			{
				props.setProperty(KEY_CLAIMED_FOR, tag);
			}

		// the salt has to survive too. save() rebuilds the file from scratch, and
		// a salt that changes is an account tag that changes - the server would see
		// a brand new account, which is the whole failure we are fixing.
		if (salt != null)
		{
			props.setProperty(KEY_SALT, salt);
		}
			Files.createDirectories(path.getParent());
			try (java.io.BufferedWriter out =
				Files.newBufferedWriter(path, StandardCharsets.UTF_8))
			{
				props.store(out, "everykill upload identity");
			}
		}
		catch (IOException e)
		{
			log.debug("everykill: could not claim the identity file", e);
		}
	}

	/** 32 hex chars, per the contract. */
	/**
	 * A stable, non-reversible tag for the logged-in account, or null when logged
	 * out or before a salt exists.
	 *
	 * <p>Lets the server prove two accounts on one machine are different accounts
	 * without being told either name.
	 */
	public synchronized String accountTag()
	{
		return myTag();
	}

	// the profile key is base64 of the jagex account hash, so this is keyed per
	// account (client.getAccountHash) without ever holding the raw hash.
	private String myTag()
	{
		if (synced == null || !synced.available())
		{
			return null;
		}

		if (salt == null)
		{
			salt = newClientId();
		}

		// the profile we loaded for, not whoever is on screen now. a register that
		// comes back after a relog must not stamp the new account onto this id.
		return AccountTag.of(loadedFor != null ? loadedFor : synced.profileKey(), salt);
	}

	private static String newClientId()
	{
		final byte[] bytes = new byte[16];
		new SecureRandom().nextBytes(bytes);

		final StringBuilder sb = new StringBuilder(32);
		for (byte b : bytes)
		{
			sb.append(String.format("%02x", b));
		}
		return sb.toString();
	}

	/** The logged-in rs profile right now, or null at the login screen. */
	public String currentProfile()
	{
		return synced == null ? null : synced.profileKey();
	}

	/** The rs profile the loaded identity belongs to, or null if none. */
	public synchronized String loadedProfile()
	{
		return loadedFor;
	}

	/**
	 * Whether the loaded identity is the wrong one for whoever is logged in.
	 *
	 * <p>True when nothing is loaded yet, or another account has logged in since.
	 * False at the login screen: no profile means nothing to load for, and loading
	 * then is how every account on a pc ended up on the per-machine id.
	 */
	public synchronized boolean needsLoad()
	{
		final String now = currentProfile();
		if (synced == null)
		{
			return clientId == null;
		}
		if (now == null)
		{
			return false;
		}
		return clientId == null || !now.equals(loadedFor);
	}

	public synchronized String getClientId()
	{
		return clientId;
	}

	public synchronized String getToken()
	{
		return token;
	}

	public synchronized boolean isRegistered()
	{
		return token != null && !token.isEmpty();
	}

	/**
	 * Stores the token a successful registration returned.
	 *
	 * <p>Blocking disk IO — off the client thread. This is the point the client id
	 * becomes permanent, because it is now the only thing tying us to a history.
	 */
	public synchronized void save(String newToken)
	{
		save(newToken, recoveryCode);
	}

	/** Stores the token, and the recovery code when the server just minted one. */
	public synchronized void save(String newToken, String newRecoveryCode)
	{
		save(newToken, newRecoveryCode, host);
	}

	/**
	 * Stores the token and code against the server that issued them.
	 *
	 * <p>The host is written alongside because neither a token nor a recovery code
	 * means anything to a different server. Verified live: production answered
	 * {@code "Token not recognised."} to a token the local dev server had minted, and
	 * the panel was cheerfully displaying that server's recovery code at the time.
	 */
	public synchronized void save(String newToken, String newRecoveryCode, String issuedBy)
	{
		token = newToken;
		host = issuedBy;
		if (newRecoveryCode != null)
		{
			recoveryCode = newRecoveryCode;
		}

		final Properties props = new Properties();
		props.setProperty(KEY_CLIENT_ID, clientId);
		props.setProperty(KEY_TOKEN, newToken);
		if (recoveryCode != null)
		{
			props.setProperty(KEY_RECOVERY, recoveryCode);
		}
		if (host != null)
		{
			props.setProperty(KEY_HOST, host);
		}

		// whoever writes the file owns it. this rebuilds the file from scratch, so
		// without re-stamping the claim a save would wipe it and the next game account
		// on this machine would adopt the id - which is the bug, back again.
		props.setProperty(KEY_CLAIMED, clientId);
		final String tag = myTag();
		if (tag != null)
		{
			props.setProperty(KEY_CLAIMED_FOR, tag);
		}
		// the salt too. dropping it here meant a new salt on the next load, so a
		// new account tag, and the claim above would stop matching its own owner.
		if (salt != null)
		{
			props.setProperty(KEY_SALT, salt);
		}

		mirrorToConfig();

		try
		{
			Files.createDirectories(path.getParent());
			try (var out = Files.newBufferedWriter(path, StandardCharsets.UTF_8))
			{
				props.store(out, "everykill upload identity - do not share");
			}
		}
		catch (IOException e)
		{
			// an unwritten token means re-registering next launch. register is
			// idempotent on the same client id, so that recovers silently - as long
			// as the id itself survives, which it does not here. say so loudly.
			log.warn("everykill: could not save upload identity to {}", path, e);
			throw new UncheckedIOException(e);
		}
	}

	/** The unacknowledged recovery code, or null once the user has confirmed it. */
	public synchronized String getRecoveryCode()
	{
		return recoveryCode;
	}

	/**
	 * Called when the user says they have written the code down.
	 *
	 * <p>Only then does it leave disk. Clearing it on display would mean a misclick
	 * costs someone their history.
	 */
	public synchronized void acknowledgeRecoveryCode()
	{
		recoveryCode = null;
		if (token != null)
		{
			save(token);
		}
	}

	/**
	 * Deletes the identity entirely, after a server-side erasure.
	 *
	 * <p>Unlike {@link #clearToken()} this drops the client id too, and it must. The
	 * id is what register is idempotent on, so keeping it would silently re-register
	 * into a brand new empty account on the next flush — which looks exactly like the
	 * deletion having failed.
	 */
	public synchronized void forget()
	{
		// the synced copy goes too. leaving it would resurrect a deleted account on
		// the next login, which is not what "delete my data" means.
		if (synced != null)
		{
			synced.remove(CONFIG_KEY);
		}

		clientId = null;
		token = null;
		recoveryCode = null;
		loadedFor = null;

		try
		{
			Files.deleteIfExists(path);
		}
		catch (IOException e)
		{
			log.warn("everykill: could not delete {}", path, e);
		}
	}

	/** Forgets the token but keeps the id, so the next register recovers the history. */
	public synchronized void clearToken()
	{
		token = null;
	}
}
