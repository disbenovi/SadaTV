use aes_gcm::{
    Aes256Gcm, Nonce,
    aead::{Aead, KeyInit},
};
use pbkdf2::pbkdf2_hmac;
use rand::{RngCore, rngs::OsRng};
use sha2::{Digest, Sha256};
use zeroize::{Zeroize, ZeroizeOnDrop, Zeroizing};

use crate::TiviError;

pub const MASTER_KEY_LEN: usize = 32;
pub const AES_GCM_NONCE_LEN: usize = 12;
pub const AES_GCM_TAG_LEN: usize = 16;
pub const PIN_SALT_LEN: usize = 16;
pub const PIN_HASH_LEN: usize = 32;
pub const PIN_PBKDF2_ITERATIONS: u32 = 100_000;

const KEY_CHECK_PLAINTEXT: &[u8] = b"sadatv-vault-key-check-v1";

/// AES-256-GCM credential and stream-URL vault backed by a 32-byte master key.
#[derive(Zeroize, ZeroizeOnDrop)]
pub struct Vault {
    key: [u8; MASTER_KEY_LEN],
}

impl Vault {
    /// Creates a `Vault` from a 32-byte master key slice.
    pub fn from_slice(key: &[u8]) -> Result<Self, TiviError> {
        if key.len() != MASTER_KEY_LEN {
            return Err(TiviError::Crypto);
        }
        let mut owned = [0u8; MASTER_KEY_LEN];
        owned.copy_from_slice(key);
        Ok(Self { key: owned })
    }

    /// Encrypts plaintext bytes using AES-256-GCM with a fresh random 12-byte nonce.
    /// Output layout: `nonce (12B) || ciphertext_with_tag`.
    pub fn encrypt(&self, plaintext: &[u8]) -> Result<Vec<u8>, TiviError> {
        encrypt_with_key(&self.key, plaintext)
    }

    /// Decrypts a `nonce (12B) || ciphertext_with_tag` blob produced by [`Self::encrypt`].
    pub fn decrypt(&self, blob: &[u8]) -> Result<Zeroizing<Vec<u8>>, TiviError> {
        decrypt_with_key(&self.key, blob)
    }

    /// Encrypts a UTF-8 string using AES-256-GCM.
    pub fn encrypt_str(&self, plaintext: &str) -> Result<Vec<u8>, TiviError> {
        self.encrypt(plaintext.as_bytes())
    }

    /// Decrypts a UTF-8 string into a zeroizing buffer.
    pub fn decrypt_string(&self, blob: &[u8]) -> Result<Zeroizing<String>, TiviError> {
        let plaintext = self.decrypt(blob)?;
        let text = String::from_utf8(plaintext.to_vec()).map_err(|_| TiviError::Crypto)?;
        Ok(Zeroizing::new(text))
    }

    /// Produces an encrypted `key_check` token for `vault_meta`.
    pub fn create_key_check(&self) -> Result<Vec<u8>, TiviError> {
        self.encrypt(KEY_CHECK_PLAINTEXT)
    }

    /// Verifies an encrypted `key_check` token against this vault's key.
    pub fn verify_key_check(&self, encrypted: &[u8]) -> Result<(), TiviError> {
        let decrypted = self.decrypt(encrypted)?;
        if !constant_time_eq(&decrypted, KEY_CHECK_PLAINTEXT) {
            return Err(TiviError::Crypto);
        }
        Ok(())
    }
}

/// Encrypts `plaintext` with the supplied 32-byte key and a random 12-byte nonce.
pub fn encrypt_with_key(
    key: &[u8; MASTER_KEY_LEN],
    plaintext: &[u8],
) -> Result<Vec<u8>, TiviError> {
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| TiviError::Crypto)?;
    let mut nonce_bytes = [0u8; AES_GCM_NONCE_LEN];
    OsRng.fill_bytes(&mut nonce_bytes);
    let nonce = Nonce::from_slice(&nonce_bytes);
    let ciphertext = cipher
        .encrypt(nonce, plaintext)
        .map_err(|_| TiviError::Crypto)?;

    let mut out = Vec::with_capacity(AES_GCM_NONCE_LEN + ciphertext.len());
    out.extend_from_slice(&nonce_bytes);
    out.extend_from_slice(&ciphertext);
    Ok(out)
}

/// Decrypts `blob` (`nonce (12B) || ciphertext_with_tag`) with the supplied 32-byte key.
pub fn decrypt_with_key(
    key: &[u8; MASTER_KEY_LEN],
    blob: &[u8],
) -> Result<Zeroizing<Vec<u8>>, TiviError> {
    if blob.len() < AES_GCM_NONCE_LEN + AES_GCM_TAG_LEN {
        return Err(TiviError::Crypto);
    }
    let (nonce_bytes, ciphertext) = blob.split_at(AES_GCM_NONCE_LEN);
    let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| TiviError::Crypto)?;
    let nonce = Nonce::from_slice(nonce_bytes);
    let plaintext = cipher
        .decrypt(nonce, ciphertext)
        .map_err(|_| TiviError::Crypto)?;
    Ok(Zeroizing::new(plaintext))
}

/// Derives a 32-byte key using PBKDF2-HMAC-SHA256.
pub fn pbkdf2_hmac_sha256(secret: &[u8], salt: &[u8], iterations: u32) -> Zeroizing<[u8; 32]> {
    let mut derived = Zeroizing::new([0u8; 32]);
    pbkdf2_hmac::<Sha256>(secret, salt, iterations, &mut *derived);
    derived
}

/// Hashes a user PIN with a random 16-byte salt and 100,000 PBKDF2-HMAC-SHA256 iterations.
/// Returns `salt (16B) || hash (32B)`.
pub fn hash_pin(pin: &str) -> Result<Vec<u8>, TiviError> {
    if pin.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "PIN cannot be empty".to_string(),
        });
    }
    let pin_bytes = Zeroizing::new(pin.as_bytes().to_vec());
    let mut salt = [0u8; PIN_SALT_LEN];
    OsRng.fill_bytes(&mut salt);
    let derived = pbkdf2_hmac_sha256(&pin_bytes, &salt, PIN_PBKDF2_ITERATIONS);

    let mut stored = Vec::with_capacity(PIN_SALT_LEN + PIN_HASH_LEN);
    stored.extend_from_slice(&salt);
    stored.extend_from_slice(&*derived);
    Ok(stored)
}

/// Verifies a PIN against a stored `salt (16B) || hash (32B)` blob in constant time.
pub fn verify_pin(pin: &str, stored_blob: &[u8]) -> Result<bool, TiviError> {
    if stored_blob.len() != PIN_SALT_LEN + PIN_HASH_LEN {
        return Err(TiviError::Crypto);
    }
    let (salt, expected_hash) = stored_blob.split_at(PIN_SALT_LEN);
    let pin_bytes = Zeroizing::new(pin.as_bytes().to_vec());
    let actual_hash = pbkdf2_hmac_sha256(&pin_bytes, salt, PIN_PBKDF2_ITERATIONS);
    Ok(constant_time_eq(expected_hash, &*actual_hash))
}

/// Computes deterministic 64-char lowercase hex ID:
/// `hex(sha256(playlist_id || "\x1f" || kind_tag || "\x1f" || provider_stream_id))`.
pub fn deterministic_id(playlist_id: &str, kind_tag: &str, provider_stream_id: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(playlist_id.as_bytes());
    hasher.update(b"\x1f");
    hasher.update(kind_tag.as_bytes());
    hasher.update(b"\x1f");
    hasher.update(provider_stream_id.as_bytes());
    let digest = hasher.finalize();
    hex_lower(&digest)
}

/// Validates transport security for a URL, rejecting cleartext HTTP unless explicitly allowed.
pub fn validate_url_transport(url: &str, allow_cleartext_http: bool) -> Result<(), TiviError> {
    let trimmed = url.trim();
    if trimmed.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "URL cannot be empty".to_string(),
        });
    }
    let Some((scheme_raw, rest)) = trimmed.split_once("://") else {
        return Err(TiviError::InvalidInput {
            reason: "URL must include a scheme".to_string(),
        });
    };
    if rest.is_empty() {
        return Err(TiviError::InvalidInput {
            reason: "URL host cannot be empty".to_string(),
        });
    }

    let scheme = scheme_raw.to_ascii_lowercase();
    match scheme.as_str() {
        "https" | "rtsps" => Ok(()),
        "http" | "rtsp" | "rtmp" => {
            if allow_cleartext_http {
                Ok(())
            } else {
                Err(TiviError::CleartextBlocked)
            }
        }
        _ => Err(TiviError::InvalidInput {
            reason: "Unsupported URL scheme".to_string(),
        }),
    }
}

/// Extracts `scheme://host[:port]` from an HTTP(S) URL, stripping credentials, paths, and queries.
pub fn extract_server_host(url: &str) -> Result<String, TiviError> {
    let trimmed = url.trim();
    let Some((scheme_raw, rest)) = trimmed.split_once("://") else {
        return Err(TiviError::InvalidInput {
            reason: "Invalid server URL".to_string(),
        });
    };
    let scheme = scheme_raw.to_ascii_lowercase();
    if scheme != "http" && scheme != "https" {
        return Err(TiviError::InvalidInput {
            reason: "Server URL must use http:// or https://".to_string(),
        });
    }

    let authority_end = rest.find(['/', '?', '#']).unwrap_or(rest.len());
    let authority = &rest[..authority_end];
    let host_port = match authority.rsplit_once('@') {
        Some((_, hp)) => hp,
        None => authority,
    };

    if host_port.is_empty() || host_port.chars().any(char::is_whitespace) {
        return Err(TiviError::InvalidInput {
            reason: "Invalid server host".to_string(),
        });
    }

    validate_host_port(host_port)?;

    Ok(format!("{scheme}://{}", host_port.to_ascii_lowercase()))
}

fn validate_host_port(host_port: &str) -> Result<(), TiviError> {
    if let Some(after_open) = host_port.strip_prefix('[') {
        let Some((ipv6_host, suffix)) = after_open.split_once(']') else {
            return Err(TiviError::InvalidInput {
                reason: "Invalid IPv6 host".to_string(),
            });
        };
        if ipv6_host.is_empty() {
            return Err(TiviError::InvalidInput {
                reason: "Empty server host".to_string(),
            });
        }
        if !suffix.is_empty() {
            let Some(port_str) = suffix.strip_prefix(':') else {
                return Err(TiviError::InvalidInput {
                    reason: "Invalid server port".to_string(),
                });
            };
            validate_port(port_str)?;
        }
        return Ok(());
    }

    match host_port.split_once(':') {
        Some((host, port_str)) => {
            if host.is_empty() || port_str.contains(':') {
                return Err(TiviError::InvalidInput {
                    reason: "Invalid server host or port".to_string(),
                });
            }
            validate_port(port_str)?;
        }
        None => {
            if host_port.is_empty() {
                return Err(TiviError::InvalidInput {
                    reason: "Empty server host".to_string(),
                });
            }
        }
    }
    Ok(())
}

fn validate_port(port_str: &str) -> Result<(), TiviError> {
    if port_str.is_empty() || !port_str.bytes().all(|b| b.is_ascii_digit()) {
        return Err(TiviError::InvalidInput {
            reason: "Invalid server port".to_string(),
        });
    }
    let port: u16 = port_str.parse().map_err(|_| TiviError::InvalidInput {
        reason: "Server port out of range".to_string(),
    })?;
    if port == 0 {
        return Err(TiviError::InvalidInput {
            reason: "Server port must be non-zero".to_string(),
        });
    }
    Ok(())
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn hex_lower(bytes: &[u8]) -> String {
    const HEX: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &byte in bytes {
        out.push(HEX[(byte >> 4) as usize] as char);
        out.push(HEX[(byte & 0x0f) as usize] as char);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_key(seed: u8) -> [u8; 32] {
        [seed; 32]
    }

    #[test]
    fn aes_gcm_encrypt_decrypt_roundtrip_and_unique_nonces() {
        let Ok(vault) = Vault::from_slice(&test_key(0x42)) else {
            panic!("vault init should succeed");
        };
        let secret = "https://user:pass@stream.example.com/live/123.m3u8";
        let Ok(c1) = vault.encrypt_str(secret) else {
            panic!("encrypt 1 should succeed");
        };
        let Ok(c2) = vault.encrypt_str(secret) else {
            panic!("encrypt 2 should succeed");
        };
        assert_ne!(c1, c2, "random 12-byte nonce must produce distinct blobs");
        assert!(c1.len() >= AES_GCM_NONCE_LEN + AES_GCM_TAG_LEN + secret.len());

        let Ok(p1) = vault.decrypt_string(&c1) else {
            panic!("decrypt 1 should succeed");
        };
        let Ok(p2) = vault.decrypt_string(&c2) else {
            panic!("decrypt 2 should succeed");
        };
        assert_eq!(&*p1, secret);
        assert_eq!(&*p2, secret);
    }

    #[test]
    fn aes_gcm_rejects_wrong_key_tampered_ciphertext_and_short_blobs() {
        let Ok(vault1) = Vault::from_slice(&test_key(0x11)) else {
            panic!("vault1 init should succeed");
        };
        let Ok(vault2) = Vault::from_slice(&test_key(0x22)) else {
            panic!("vault2 init should succeed");
        };
        let Ok(mut encrypted) = vault1.encrypt(b"provider-secret-payload") else {
            panic!("encrypt should succeed");
        };

        assert!(matches!(vault2.decrypt(&encrypted), Err(TiviError::Crypto)));
        assert!(matches!(
            vault1.decrypt(&encrypted[..10]),
            Err(TiviError::Crypto)
        ));

        // Flip a byte in the ciphertext/tag region.
        let last_idx = encrypted.len() - 1;
        encrypted[last_idx] ^= 0x01;
        assert!(matches!(vault1.decrypt(&encrypted), Err(TiviError::Crypto)));

        // Flip a byte in the nonce region.
        encrypted[last_idx] ^= 0x01;
        encrypted[0] ^= 0x80;
        assert!(matches!(vault1.decrypt(&encrypted), Err(TiviError::Crypto)));

        // Wrong key length rejected.
        assert!(matches!(
            Vault::from_slice(&[0u8; 31]),
            Err(TiviError::Crypto)
        ));
    }

    #[test]
    fn key_check_verifies_matching_key_and_rejects_mismatch() {
        let Ok(vault1) = Vault::from_slice(&test_key(0xAA)) else {
            panic!("vault1 init should succeed");
        };
        let Ok(vault2) = Vault::from_slice(&test_key(0xBB)) else {
            panic!("vault2 init should succeed");
        };
        let Ok(mut token) = vault1.create_key_check() else {
            panic!("create_key_check should succeed");
        };
        assert!(vault1.verify_key_check(&token).is_ok());
        assert!(matches!(
            vault2.verify_key_check(&token),
            Err(TiviError::Crypto)
        ));

        token[AES_GCM_NONCE_LEN] ^= 0xFF;
        assert!(matches!(
            vault1.verify_key_check(&token),
            Err(TiviError::Crypto)
        ));
    }

    #[test]
    fn pin_hash_and_verify_pbkdf2() {
        let Ok(h1) = hash_pin("2580") else {
            panic!("hash_pin 1 should succeed");
        };
        let Ok(h2) = hash_pin("2580") else {
            panic!("hash_pin 2 should succeed");
        };
        assert_eq!(h1.len(), PIN_SALT_LEN + PIN_HASH_LEN);
        assert_ne!(h1, h2, "salted PBKDF2 hashes should differ across calls");

        assert_eq!(verify_pin("2580", &h1).ok(), Some(true));
        assert_eq!(verify_pin("0000", &h1).ok(), Some(false));
        assert!(matches!(
            verify_pin("2580", &h1[..20]),
            Err(TiviError::Crypto)
        ));
        assert!(matches!(hash_pin(""), Err(TiviError::InvalidInput { .. })));
    }

    #[test]
    fn deterministic_id_matches_spec_format() {
        let id_a = deterministic_id("pl-1", "live", "42");
        let id_b = deterministic_id("pl-1", "live", "42");
        let id_other_kind = deterministic_id("pl-1", "movie", "42");

        assert_eq!(id_a, id_b);
        assert_ne!(id_a, id_other_kind);
        assert_eq!(id_a.len(), 64);
        assert!(id_a.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')));

        // Unit separator prevents boundary ambiguity: ("ab", "c") != ("a", "bc")
        assert_ne!(
            deterministic_id("ab", "live", "c"),
            deterministic_id("a", "live", "bc")
        );
    }

    #[test]
    fn url_host_extraction_and_cleartext_validation() {
        assert_eq!(
            extract_server_host(
                "HTTPS://alice:secret@Stream.Example.COM:8443/get.php?username=a&password=b#frag"
            )
            .ok(),
            Some("https://stream.example.com:8443".to_string())
        );
        assert_eq!(
            extract_server_host("http://[::1]:8080/portal.php").ok(),
            Some("http://[::1]:8080".to_string())
        );
        assert!(matches!(
            extract_server_host("ftp://example.com/file"),
            Err(TiviError::InvalidInput { .. })
        ));

        assert!(validate_url_transport("https://example.com/live.m3u8", false).is_ok());
        assert!(matches!(
            validate_url_transport("http://example.com/live.m3u8", false),
            Err(TiviError::CleartextBlocked)
        ));
        assert!(validate_url_transport("http://example.com/live.m3u8", true).is_ok());
    }
}
