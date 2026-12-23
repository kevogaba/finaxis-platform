/**
 * Messages to members and the people related to them (#536, ADR 0062 P6): the port a module calls
 * to have one sent ({@code MemberMessaging}) and the port that says who the recipient is at send
 * time ({@code RecipientDirectory}). {@code notifications} implements the first and {@code member}
 * the second.
 */
@org.springframework.modulith.NamedInterface("messaging")
package com.finaxis.platform.common.messaging;
