package org.oriso.addonservice.serviceaccess;

import java.util.Optional;

/** Who presents a credential: the name of the add-on it belongs to, if any. */
public interface AddonIdentity {

  Optional<String> addonOf(String credential);
}
