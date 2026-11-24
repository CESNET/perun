package cz.metacentrum.perun.registrar;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import cz.metacentrum.perun.core.api.ExtSource;
import cz.metacentrum.perun.core.api.ExtSourcesManager;
import cz.metacentrum.perun.core.api.PerunSession;
import cz.metacentrum.perun.core.api.User;
import cz.metacentrum.perun.core.api.UserExtSource;
import cz.metacentrum.perun.registrar.exceptions.InvalidTokenException;
import cz.metacentrum.perun.registrar.model.EnrichedIdentity;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.Before;
import org.junit.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcPerunTemplate;

public class ConsolidatorManagerIntegrationTest extends AbstractRegistrarIntegrationTest {

  @Autowired
  private ConsolidatorManager consolidatorManager;
  @Autowired
  private DataSource dataSource;
  private JdbcPerunTemplate jdbc;

  @Before
  public void setUpConsolidatorManagerTest() throws Exception {
    jdbc = new JdbcPerunTemplate(dataSource);
    perun.getExtSourcesManagerBl().createExtSource(session,
        new ExtSource(0, "https://token-provider.example", ExtSourcesManager.EXTSOURCE_IDP), null);
  }

  @Test
  public void getIdentityByConsolidatorTokenDoesNotConsumeToken() throws Exception {
    System.out.println("getIdentityByConsolidatorTokenDoesNotConsumeToken");

    User user = new User(1, "Token", "Preview", "", "", "");
    user = perun.getUsersManagerBl().createUser(session, user);
    PerunSession tokenSession = getUserSession(user);

    String token = consolidatorManager.getConsolidatorToken(tokenSession);

    EnrichedIdentity identity = consolidatorManager.getIdentityByConsolidatorToken(session, token);
    assertNotNull(identity);
    assertEquals(tokenSession.getPerunPrincipal().getActor(), identity.getName());
    assertEquals(tokenSession.getPerunPrincipal().getExtSourceName(), identity.getOrganization());
    assertTokenIdentity(identity, tokenSession);

    EnrichedIdentity identityAgain = consolidatorManager.getIdentityByConsolidatorToken(session, token);
    assertNotNull(identityAgain);
    assertTokenIdentity(identityAgain, tokenSession);
  }

  @Test
  public void getIdentityByConsolidatorTokenReturnsTokenIdentityWithoutUser() throws Exception {
    System.out.println("getIdentityByConsolidatorTokenReturnsTokenIdentityWithoutUser");

    PerunSession tokenSession = getNoUserSession("https://unknown-token-provider.example", ExtSourcesManager.EXTSOURCE_IDP);
    String token = consolidatorManager.getConsolidatorToken(tokenSession);
    String secondToken = consolidatorManager.getConsolidatorToken(tokenSession);

    assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
    assertNotEquals(token, secondToken);

    EnrichedIdentity identity = consolidatorManager.getIdentityByConsolidatorToken(session, token);
    assertNotNull(identity);
    assertEquals(0, identity.getId());
    assertEquals(tokenSession.getPerunPrincipal().getActor(), identity.getName());
    assertEquals(0, identity.getIdentities().get(0).getExtSource().getId());
    assertTokenIdentity(identity, tokenSession);

    EnrichedIdentity identityAgain = consolidatorManager.getIdentityByConsolidatorToken(session, token);
    assertTokenIdentity(identityAgain, tokenSession);
  }

  @Test
  public void getIdentityByConsolidatorTokenIncludesFriendlyMetadata() throws Exception {
    System.out.println("getIdentityByConsolidatorTokenIncludesFriendlyMetadata");

    PerunSession tokenSession = getNoUserSession("https://token-provider.example", ExtSourcesManager.EXTSOURCE_IDP);
    tokenSession.getPerunPrincipal().setAdditionalInformations(Map.of(
        "displayName", "Example Human",
        "o", "Example University",
        "mail", "john.doe@example.org;second.person@example.com",
        "eppn", "example-person@muni.cz",
        "sourceIdPName", "Friendly IdP",
        "IdPOrganizationName", "Example Organization",
        "authenticating-authority", "https://issuer.example.org",
        "unlisted", "not for preview",
        "accessToken", "test-access-token",
        "certificate", "test-certificate"));
    String token = consolidatorManager.getConsolidatorToken(tokenSession);
    String tokenPayload = jdbc.queryForObject(
        "select additional_information::text from consolidator_tokens where token=?", String.class, token);
    assertTrue("Non-sensitive metadata must remain available for consolidation", tokenPayload.contains("unlisted"));
    assertFalse("Access tokens must not be stored", tokenPayload.contains("test-access-token"));
    assertTrue("Certificates must remain available for consolidation", tokenPayload.contains("test-certificate"));

    EnrichedIdentity identity = consolidatorManager.getIdentityByConsolidatorToken(session, token);
    assertEquals("Example Human", identity.getName());
    assertEquals("Example University", identity.getOrganization());
    assertEquals("j****e@example.org; s****n@example.com", identity.getEmail());
    assertTrue(identity.getIdentities().get(0).getExtSource().getId() > 0);
    Map<String, String> attributes = identity.getIdentities().get(0).getAttributes();
    assertEquals("Friendly IdP", attributes.get("sourceIdPName"));
    assertEquals("Example Organization", attributes.get("IdPOrganizationName"));
    assertEquals("https://issuer.example.org", attributes.get("authenticating-authority"));
    assertEquals("example-person@muni.cz", attributes.get("eppn"));
    assertNull(attributes.get("unlisted"));
    assertTokenIdentity(identity, tokenSession);
  }

  @Test
  public void consolidateIdentityUsingTokenKeepsTokenForAuditing() throws Exception {
    System.out.println("consolidateIdentityUsingTokenKeepsTokenForAuditing");

    User user = new User(1, "Token", "Audit", "", "", "");
    user = perun.getUsersManagerBl().createUser(session, user);
    PerunSession tokenSession = getUserSession(user);

    String token = consolidatorManager.getConsolidatorToken(tokenSession);

    PerunSession consolidatingSession = getNoUserSession("consolidatorTestSource2", ExtSourcesManager.EXTSOURCE_IDP);
    List<UserExtSource> extSources =
        consolidatorManager.consolidateIdentityUsingToken(consolidatingSession, token);

    assertNotNull(extSources);
    assertTrue(extSources.stream().anyMatch(ues ->
        "consolidatorTestSource2".equals(ues.getExtSource().getName())));
    assertThrows(InvalidTokenException.class,
        () -> consolidatorManager.getIdentityByConsolidatorToken(session, token));
    assertEquals(user.getId(), getConsolidatedUserId(token));
  }

  @Test
  public void expiredConsolidatorTokenIsInvalid() throws Exception {
    System.out.println("expiredConsolidatorTokenIsInvalid");

    User user = new User(1, "Token", "Expired", "", "", "");
    user = perun.getUsersManagerBl().createUser(session, user);
    PerunSession tokenSession = getUserSession(user);

    String token = consolidatorManager.getConsolidatorToken(tokenSession);
    expireConsolidatorToken(token);

    assertThrows(InvalidTokenException.class, () -> consolidatorManager.getIdentityByConsolidatorToken(session, token));
    assertThrows(InvalidTokenException.class,
        () -> consolidatorManager.consolidateIdentityUsingToken(tokenSession, token));
  }

  @Test
  public void unknownConsolidatorTokenIsInvalid() throws Exception {
    System.out.println("unknownConsolidatorTokenIsInvalid");

    assertThrows(InvalidTokenException.class,
        () -> consolidatorManager.getIdentityByConsolidatorToken(session, "unknown-token"));
  }

  private void assertTokenIdentity(EnrichedIdentity identity, PerunSession tokenSession) {
    assertNotNull(identity);
    assertEquals(tokenSession.getPerunPrincipal().getActor(),
        identity.getIdentities().get(0).getAttributes().get("actor"));
    assertEquals(1, identity.getIdentities().size());
    ExtSource extSource = identity.getIdentities().get(0).getExtSource();
    assertEquals(tokenSession.getPerunPrincipal().getExtSourceName(), extSource.getName());
    assertEquals(tokenSession.getPerunPrincipal().getExtSourceType(), extSource.getType());
  }

  private void expireConsolidatorToken(String token) {
    assertEquals(1, jdbc.update(
        "update consolidator_tokens set expiration = now() - interval '1 minute' where token=?", token));
  }

  private int getConsolidatedUserId(String token) {
    Integer userId = jdbc.queryForObject("select user_id from consolidator_tokens where token=?",
        Integer.class, token);
    assertNotNull(userId);
    return userId;
  }

}
