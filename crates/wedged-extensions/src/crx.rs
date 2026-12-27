//! Decode identity metadata only. Importers must not treat this as signature
//! verification or use the claimed ID to replace an existing installation.
use crate::{Error, Result};
use prost::Message;
use sha2::{Digest, Sha256};

#[derive(Message)]
struct CrxFileHeader {
    #[prost(message, repeated, tag = "2")]
    sha256_with_rsa: Vec<Proof>,
    #[prost(message, repeated, tag = "3")]
    sha256_with_ecdsa: Vec<Proof>,
    #[prost(bytes, optional, tag = "10000")]
    signed_header_data: Option<Vec<u8>>,
}

#[derive(Message)]
struct Proof {
    #[prost(bytes, tag = "1")]
    public_key: Vec<u8>,
}

#[derive(Message)]
struct SignedData {
    #[prost(bytes, tag = "1")]
    crx_id: Vec<u8>,
}

#[derive(Debug)]
pub struct Crx3<'a> {
    pub extension_id: String,
    pub public_key: Option<Vec<u8>>,
    pub zip: &'a [u8],
}

pub(crate) fn encode_id(bytes: &[u8]) -> String {
    bytes[..16]
        .iter()
        .flat_map(|b| [b >> 4, b & 15])
        .map(|n| char::from(b'a' + n))
        .collect()
}

pub fn extension_id_from_public_key(key: &[u8]) -> String {
    encode_id(&Sha256::digest(key))
}

pub fn parse_crx3(bytes: &[u8]) -> Result<Crx3<'_>> {
    let (prefix, rest) = bytes.split_first_chunk::<12>().ok_or(Error::Crx)?;
    if &prefix[..4] != b"Cr24" || prefix[4..8] != 3u32.to_le_bytes() {
        return Err(Error::Crx);
    }
    let size = u32::from_le_bytes(prefix[8..].try_into().unwrap()) as usize;
    if size > 1 << 20 {
        return Err(Error::Crx);
    }
    let (header, zip) = rest.split_at_checked(size).ok_or(Error::Crx)?;
    if !zip.starts_with(b"PK\x03\x04") {
        return Err(Error::Crx);
    }
    let header = CrxFileHeader::decode(header).map_err(|_| Error::Crx)?;
    let signed_id = header
        .signed_header_data
        .map(|data| {
            let signed = SignedData::decode(data.as_slice()).map_err(|_| Error::Crx)?;
            if signed.crx_id.len() != 16 {
                return Err(Error::Crx);
            }
            Ok(encode_id(&signed.crx_id))
        })
        .transpose()?;
    // Store packages can have multiple proofs. Select the developer key,
    // which is not necessarily the first proof.
    let mut keys = header
        .sha256_with_rsa
        .into_iter()
        .chain(header.sha256_with_ecdsa)
        .map(|proof| proof.public_key)
        .peekable();
    let public_key = if keys.peek().is_some() {
        Some(
            keys.find(|k| {
                !k.is_empty()
                    && signed_id
                        .as_ref()
                        .is_none_or(|id| &extension_id_from_public_key(k) == id)
            })
            .ok_or(Error::Crx)?,
        )
    } else {
        None
    };
    let extension_id = signed_id
        .or_else(|| public_key.as_deref().map(extension_id_from_public_key))
        .ok_or(Error::Crx)?;
    Ok(Crx3 {
        extension_id,
        public_key,
        zip,
    })
}
