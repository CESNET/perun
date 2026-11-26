package cz.metacentrum.perun.registrar.impl;

import static cz.metacentrum.perun.core.api.PerunPrincipal.ISSUER;
import static java.util.Comparator.comparing;

import cz.metacentrum.perun.core.api.Attribute;
import cz.metacentrum.perun.core.api.AttributesManager;
import cz.metacentrum.perun.core.api.AuthzResolver;
import cz.metacentrum.perun.core.api.BeansUtils;
import cz.metacentrum.perun.core.api.EnrichedExtSource;
import cz.metacentrum.perun.core.api.ExtSource;
import cz.metacentrum.perun.core.api.ExtSourcesManager;
import cz.metacentrum.perun.core.api.Group;
import cz.metacentrum.perun.core.api.PerunClient;
import cz.metacentrum.perun.core.api.PerunPrincipal;
import cz.metacentrum.perun.core.api.PerunSession;
import cz.metacentrum.perun.core.api.RichUser;
import cz.metacentrum.perun.core.api.User;
import cz.metacentrum.perun.core.api.UserExtSource;
import cz.metacentrum.perun.core.api.Vo;
import cz.metacentrum.perun.core.api.exceptions.AttributeNotExistsException;
import cz.metacentrum.perun.core.api.exceptions.ExtSourceNotExistsException;
import cz.metacentrum.perun.core.api.exceptions.InternalErrorException;
import cz.metacentrum.perun.core.api.exceptions.PerunException;
import cz.metacentrum.perun.core.api.exceptions.PrivilegeException;
import cz.metacentrum.perun.core.api.exceptions.UserNotExistsException;
import cz.metacentrum.perun.core.api.exceptions.WrongAttributeAssignmentException;
import cz.metacentrum.perun.core.bl.PerunBl;
import cz.metacentrum.perun.core.bl.UsersManagerBl;
import cz.metacentrum.perun.core.blImpl.AuthzResolverBlImpl;
import cz.metacentrum.perun.core.blImpl.PerunBlImpl;
import cz.metacentrum.perun.core.entry.ExtSourcesManagerEntry;
import cz.metacentrum.perun.core.impl.Utils;
import cz.metacentrum.perun.oidc.UserInfoEndpointCall;
import cz.metacentrum.perun.oidc.UserInfoEndpointResponse;
import cz.metacentrum.perun.registrar.ConsolidatorManager;
import cz.metacentrum.perun.registrar.RegistrarManager;
import cz.metacentrum.perun.registrar.exceptions.IdentitiesAlreadyJoinedException;
import cz.metacentrum.perun.registrar.exceptions.IdentityAlreadyInUseException;
import cz.metacentrum.perun.registrar.exceptions.IdentityIsSameException;
import cz.metacentrum.perun.registrar.exceptions.IdentityUnknownException;
import cz.metacentrum.perun.registrar.exceptions.InvalidTokenException;
import cz.metacentrum.perun.registrar.model.Application;
import cz.metacentrum.perun.registrar.model.ApplicationFormItem;
import cz.metacentrum.perun.registrar.model.ApplicationFormItemData;
import cz.metacentrum.perun.registrar.model.EnrichedIdentity;
import cz.metacentrum.perun.registrar.model.Identity;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import javax.sql.DataSource;
import org.apache.commons.lang3.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcPerunTemplate;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manager for Identity consolidation in Registrar.
 *
 * @author Pavel Zlámal <zlamal@cesnet.cz>
 */
public class ConsolidatorManagerImpl implements ConsolidatorManager {

  private static final Logger LOG = LoggerFactory.getLogger(ConsolidatorManagerImpl.class);
  private static final Set<String> EXT_SOURCES_MULTIPLE_IDENTIFIERS =
      BeansUtils.getCoreConfig().getExtSourcesMultipleIdentifiers();
  private static JsonMapper objectMapper = JsonMapper.builder().build();
  private static UserInfoEndpointCall userInfoEndpointCall = new UserInfoEndpointCall();
  @Autowired
  RegistrarManager registrarManager;
  @Autowired
  PerunBl perun;
  private JdbcPerunTemplate jdbc;
  private PerunSession registrarSession;
  private static final String TOKEN_LOCK_SELECT_QUERY =
      "select additional_information::text as additional_information, user_id as user_id from consolidator_tokens " +
          "where token=? and expiration > now() and consolidated_at is null for update";
  private static final SecureRandom TOKEN_RANDOM = new SecureRandom();

  @Override
  public List<EnrichedIdentity> checkForSimilarRichIdentities(PerunSession sess) throws PerunException {
    return convertToEnrichedIdentities(findSimilarRichUsers(sess));
  }

  @Override
  public List<Identity> checkForSimilarUsers(PerunSession sess) throws PerunException {
    return convertToIdentities(findSimilarRichUsers(sess));

  }

  @Override
  public List<Identity> checkForSimilarUsers(PerunSession sess, Vo vo, Group group, Application.AppType type)
      throws PerunException {

    Application app = getLatestApplication(sess, vo, group, type);
    if (app != null) {
      return checkForSimilarUsers(sess, app.getId());
    } else {
      return new ArrayList<>();
    }
  }

  @Override
  public List<Identity> checkForSimilarUsers(PerunSession sess, List<ApplicationFormItemData> formItems)
      throws PerunException {

    if (sess.getPerunPrincipal().getUser() != null || formItems == null) {
      return new ArrayList<>();
    }

    Set<RichUser> res = new HashSet<>();
    List<String> attrNames = new ArrayList<>();
    attrNames.add("urn:perun:user:attribute-def:def:preferredMail");
    attrNames.add("urn:perun:user:attribute-def:def:organization");

    for (ApplicationFormItemData item : formItems) {

      String value = item.getValue();

      if (item.getFormItem().getType().equals(ApplicationFormItem.Type.VALIDATED_EMAIL)) {
        // search by email
        if (value != null && !value.isEmpty()) {
          res.addAll(perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(sess, value, attrNames));
        }
      }
      if (Objects.equals(item.getFormItem().getPerunDestinationAttribute(),
          "urn:perun:user:attribute-def:core:displayName")) {
        // search by name
        if (value != null && !value.isEmpty()) {
          res.addAll(perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(sess, value, attrNames));
        }
      }

    }

    return convertToIdentities(new ArrayList<>(res));

  }

  @Override
  public List<Identity> checkForSimilarUsers(PerunSession sess, Map<String, String> applicationData)
      throws PerunException {
    Set<RichUser> res = new HashSet<>();
    List<String> attrNames = new ArrayList<>();
    attrNames.add("urn:perun:user:attribute-def:def:preferredMail");
    attrNames.add("urn:perun:user:attribute-def:def:organization");

    if (sess.getPerunPrincipal().getUser() != null || applicationData == null) {
      return new ArrayList<>();
    }

    for (Map.Entry<String, String> entry : applicationData.entrySet()) {
      String value = entry.getValue();
      String destination = entry.getKey();
      // for now Registrar adds a VALIDATED_EMAIL entry for email type items, as the set destination attr might vary
      if (destination.equals("urn:perun:user:attribute-def:core:displayName") ||
          destination.equals("VALIDATED_EMAIL")) {
        if (value != null && !value.isEmpty()) {
          res.addAll(perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(sess, value, attrNames));
        }
      }
    }
    return convertToIdentities(new ArrayList<>(res));
  }

  @Override
  public List<Identity> checkForSimilarUsers(PerunSession sess, int appId) throws PerunException {

    String email = "";
    String name = "";
    List<RichUser> result = new ArrayList<>();

    List<String> attrNames = new ArrayList<>();
    attrNames.add("urn:perun:user:attribute-def:def:preferredMail");
    attrNames.add("urn:perun:user:attribute-def:def:organization");

    Application app = registrarManager.getApplicationById(registrarSession, appId);

    //Authorization
    if (app.getGroup() != null) {
      if (!AuthzResolver.authorizedInternal(sess, "group-checkForSimilarUsers_int_policy",
          Arrays.asList(app.getGroup(), app.getVo())) && !AuthzResolver.selfAuthorizedForApplication(sess, app)) {
        throw new PrivilegeException("checkForSimilarUsers");
      }
    } else {
      if (!AuthzResolver.authorizedInternal(sess, "vo-checkForSimilarUsers_int_policy",
          Collections.singletonList(app.getVo())) && !AuthzResolver.selfAuthorizedForApplication(sess, app)) {
        throw new PrivilegeException("checkForSimilarUsers");
      }
    }

    // only for initial VO applications if user==null
    if (app.getType().equals(Application.AppType.INITIAL) && app.getGroup() == null && app.getUser() == null) {

      try {
        LinkedHashMap<String, String> additionalAttributes = BeansUtils.stringToMapOfAttributes(app.getFedInfo());
        PerunPrincipal applicationPrincipal =
            new PerunPrincipal(app.getCreatedBy(), app.getExtSourceName(), app.getExtSourceType(),
                app.getExtSourceLoa(), additionalAttributes);
        User u = perun.getUsersManagerBl().getUserByExtSourceInformation(registrarSession, applicationPrincipal);

        if (u != null) {
          // user connected his identity after app creation and before it's approval.
          // do not show error message in GUI by returning an empty array.
          return convertToIdentities(result);
        }
      } catch (Exception ex) {
        // we don't care, let's try to search by name
      }

      List<ApplicationFormItemData> data = registrarManager.getApplicationDataById(sess, appId);

      // search by email, which should be unique (check is more precise)
      for (ApplicationFormItemData item : data) {
        if ("urn:perun:user:attribute-def:def:preferredMail".equals(
            item.getFormItem().getPerunDestinationAttribute())) {
          email = item.getValue();
        }
        if (email != null && !email.isEmpty()) {
          break;
        }
      }

      List<RichUser> users = (email != null && !email.isEmpty()) ?
          perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(registrarSession, email, attrNames) :
          new ArrayList<>();

      if (users != null && !users.isEmpty()) {
        // found by preferredMail
        return convertToIdentities(users);
      }

      // search by different mail

      email = ""; // clear previous value
      for (ApplicationFormItemData item : data) {
        if ("urn:perun:member:attribute-def:def:mail".equals(item.getFormItem().getPerunDestinationAttribute())) {
          email = item.getValue();
        }
        if (email != null && !email.isEmpty()) {
          break;
        }
      }

      users = (email != null && !email.isEmpty()) ?
          perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(registrarSession, email, attrNames) :
          new ArrayList<>();
      if (users != null && !users.isEmpty()) {
        // found by member mail
        return convertToIdentities(users);
      }

      // continue to search by display name

      for (ApplicationFormItemData item : data) {
        if (RegistrarManagerImpl.URN_USER_DISPLAY_NAME.equals(item.getFormItem().getPerunDestinationAttribute())) {
          name = item.getValue();
          // use parsed name to drop mistakes on IDP side
          try {
            if (name != null && !name.isEmpty()) {
              Map<String, String> nameMap = Utils.parseCommonName(name);
              // drop name titles to spread search
              String newName = "";
              if (nameMap.get("firstName") != null && !nameMap.get("firstName").isEmpty()) {
                newName += nameMap.get("firstName") + " ";
              }
              if (nameMap.get("lastName") != null && !nameMap.get("lastName").isEmpty()) {
                newName += nameMap.get("lastName");
              }
              // fill parsed name instead of input
              if (StringUtils.isNotBlank(newName)) {
                name = newName;
              }
            }
          } catch (Exception ex) {
            LOG.error("[REGISTRAR] Unable to parse new user's display/common name when searching for similar users.",
                ex);
          }
          if (name != null && !name.isEmpty()) {
            break;
          }
        }
      }

      users = (name != null && !name.isEmpty()) ?
          perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(registrarSession, name, attrNames) :
          new ArrayList<>();
      if (users != null && !users.isEmpty()) {
        // found by member display name
        return convertToIdentities(users);
      }

      // continue to search by last name

      name = ""; // clear previous value
      for (ApplicationFormItemData item : data) {
        if (RegistrarManagerImpl.URN_USER_LAST_NAME.equals(item.getFormItem().getPerunDestinationAttribute())) {
          name = item.getValue();
          if (name != null && !name.isEmpty()) {
            break;
          }
        }
      }

      if (name != null && !name.isEmpty()) {
        // what was found by name
        return convertToIdentities(
            perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(registrarSession, name, attrNames));
      } else {
        // not found by name
        return convertToIdentities(result);
      }

    } else {
      // not found, since not proper type of application to check users for
      return convertToIdentities(result);
    }

  }

  @Override
  public void consolidate(PerunSession sess, String accessToken) throws PerunException {
    Map<String, String> additionalInformationNonCaller = new HashMap<>();
    UserInfoEndpointResponse userInfoNonCaller = userInfoEndpointCall.getUserInfoEndpointData(accessToken,
        sess.getPerunPrincipal().getAdditionalInformations().get(ISSUER), additionalInformationNonCaller);
    if (StringUtils.isEmpty(userInfoNonCaller.getSub()) || StringUtils.isEmpty(userInfoNonCaller.getIssuer()) ||
        StringUtils.isEmpty(sess.getPerunPrincipal().getActor()) ||
        StringUtils.isEmpty(sess.getPerunPrincipal().getExtSourceName())) {
      LOG.error("Call to user info endpoint didn't found original issuer or original sub.");
      throw new InternalErrorException("Call to user info endpoint didn't found original issuer or original sub.");
    }

    //trying to find in the perun user with identity which we obtained through access token
    ExtSource extSource = perun.getExtSourcesManagerBl().getExtSourceByName(sess, userInfoNonCaller.getIssuer());
    UserExtSource ues = new UserExtSource();
    ues.setLogin(userInfoNonCaller.getSub());
    ues.setExtSource(extSource);
    User userNonCaller;
    try {
      userNonCaller = perun.getUsersManagerBl().getUserByUserExtSource(sess, ues);
    } catch (UserNotExistsException ex) {
      userNonCaller = null;
    }

    User userCaller = sess.getPerunPrincipal().getUser();
    LOG.info("User who called consolidation is: {}, Previously logged user is: {}", userCaller, userNonCaller);

    //checking if the two identity which we are want to consolidate are not the same
    //if they are the same, the consolidator doesn't make sense
    if (userInfoNonCaller.getIssuer().equals(sess.getPerunPrincipal().getExtSourceName()) &&
        userInfoNonCaller.getSub().equals(sess.getPerunPrincipal().getActor())) {
      IdentityIsSameException ex = new IdentityIsSameException(
          "You tried to join same identity with itself. Please try again but select different identity.");
      LOG.warn("User tried to join identity with itself.");
      throw ex;
    }

    //if both users are null, we have no user to whom we would add identity
    if (userCaller == null && userNonCaller == null) {
      IdentityUnknownException ex = new IdentityUnknownException(
          "Neither original or current identity is know to Perun. Please use at least one identity known to Perun.");
      ex.setLogin(ues.getLogin());
      ex.setSource(ues.getExtSource().getName());
      ex.setSourceType(ues.getExtSource().getType());
      ex.setLogin2(sess.getPerunPrincipal().getActor());
      ex.setSource2(sess.getPerunPrincipal().getExtSourceName());
      ex.setSourceType2(sess.getPerunPrincipal().getExtSourceType());
      LOG.warn("None of identities is known to Perun. Current identity: {}, previous identity: {}",
          StringUtils.join(Arrays.asList(ex.getLogin(), ex.getSource(), ex.getSourceType()), " | "),
          StringUtils.join(Arrays.asList(ex.getLogin2(), ex.getSource2(), ex.getSourceType2()), " | "));
      throw ex;
      //if for both identities there are already users, we cannot consolidate them because:
      //1. they are already linked to one user or
      //2. they are linked to two different users and support team must be called to action
    } else if (userCaller != null && userNonCaller != null) {
      if (userCaller.getId() == userNonCaller.getId()) {
        IdentitiesAlreadyJoinedException ex =
            new IdentitiesAlreadyJoinedException("You already have both identities joined.");
        LOG.warn("User already have both identities joined. User: {}, Current identity: {}, Original identity: {}",
            userCaller, StringUtils.join(
                Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
                    sess.getPerunPrincipal().getExtSourceType()), " | "),
            StringUtils.join(Arrays.asList(ues.getLogin(), ues.getExtSource().getName(), ues.getExtSource().getType()),
                " | "));
        throw ex;
      } else {
        IdentityAlreadyInUseException ex = new IdentityAlreadyInUseException(
            "Your identity is already associated with a different user. If you are really the same person," +
            " please contact support to help you.", userCaller, userNonCaller);
        LOG.warn("Identity to be joined is already used by different user. Current user: {}, Current identity: {}," +
                 " Original user: {}, Original identity: {}", userCaller, StringUtils.join(
                Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
                    sess.getPerunPrincipal().getExtSourceType()), " | "), userNonCaller,
            StringUtils.join(Arrays.asList(ues.getLogin(), ues.getExtSource().getName(), ues.getExtSource().getType()),
                " | "));
        throw ex;
      }
    }
    UserExtSource createdUes;
    //create nw Extsource and add it to existing user
    if (userCaller != null) {
      createdUes =
          createExtSourceAndUserExtSource(sess, userCaller, userInfoNonCaller.getSub(), userInfoNonCaller.getIssuer(),
              sess.getPerunPrincipal().getExtSourceType(), sess.getPerunPrincipal().getExtSourceLoa());

      ((PerunBlImpl) perun).setUserExtSourceAttributes(sess, createdUes, additionalInformationNonCaller);
      LOG.info("{} joined identities. Current identity: {}, Original identity: {}", userCaller, StringUtils.join(
          Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
              sess.getPerunPrincipal().getExtSourceType(), " | ")), StringUtils.join(
          Arrays.asList(userInfoNonCaller.getSub(), userInfoNonCaller.getIssuer(),
              sess.getPerunPrincipal().getExtSourceType()), " | "));
    } else {
      createdUes = createExtSourceAndUserExtSource(sess, userNonCaller, sess.getPerunPrincipal().getActor(),
          sess.getPerunPrincipal().getExtSourceName(), sess.getPerunPrincipal().getExtSourceType(),
          sess.getPerunPrincipal().getExtSourceLoa());
      ((PerunBlImpl) perun).setUserExtSourceAttributes(sess, createdUes,
          sess.getPerunPrincipal().getAdditionalInformations());
      LOG.info("{} joined identities. Current identity: {}, Original identity: {}", userNonCaller, StringUtils.join(
          Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
              sess.getPerunPrincipal().getExtSourceType(), " | ")), StringUtils.join(
          Arrays.asList(userInfoNonCaller.getSub(), userInfoNonCaller.getIssuer(),
              sess.getPerunPrincipal().getExtSourceType()), " | "));

    }

    AuthzResolverBlImpl.refreshSession(sess);

    if (BeansUtils.getCoreConfig().isSendIdentityAlerts()) {
      try {
        Utils.sendIdentityAddedAlerts(sess, createdUes);
      } catch (Exception e) {
        LOG.error("Failed to send identity added alerts.", e);
      }
    }
  }

  @Override
  public EnrichedIdentity getIdentityByConsolidatorToken(PerunSession sess, String token) throws PerunException {
    Map<String, Object> tokenData = getUnclaimedTokenData(token);
    if (tokenData == null) {
      throw new InvalidTokenException(
          "Your token for joining identities is no longer valid. Please retry from the start.");
    }

    Map<String, String> additionalInformation = readAdditionalInformation(readTokenIdentity(tokenData));
    String name = StringUtils.defaultIfBlank(additionalInformation.get("displayName"), additionalInformation.get("cn"));
    if (StringUtils.isBlank(name) && StringUtils.isNotBlank(additionalInformation.get("givenName")) &&
        StringUtils.isNotBlank(additionalInformation.get("sn"))) {
      name = additionalInformation.get("givenName") + " " + additionalInformation.get("sn");
    }
    String actor = (String) tokenData.get("actor");
    String extSourceName = (String) tokenData.get("ext_source_name");
    EnrichedIdentity identity = new EnrichedIdentity();
    identity.setName(StringUtils.defaultIfBlank(name, actor));
    identity.setEmail(maskEmails(additionalInformation.get("mail")));
    identity.setOrganization(StringUtils.defaultIfBlank(additionalInformation.get("o"), extSourceName));

    ExtSource extSource;
    try {
      extSource = perun.getExtSourcesManagerBl().getExtSourceByName(registrarSession, extSourceName);
    } catch (ExtSourceNotExistsException ex) {
      // A previously unknown provider may only be registered during consolidation. Dummy is enough for preview.
      extSource = new ExtSource(extSourceName, (String) tokenData.get("ext_source_type"));
    }
    EnrichedExtSource enrichedExtSource = new EnrichedExtSource(extSource);
    // Expose only display metadata, not arbitrary authentication data from the token payload.
    Map<String, String> providerAttributes = new LinkedHashMap<>();
    providerAttributes.put("actor", actor);
    for (String key : List.of("sourceIdPName", "IdPOrganizationName", "authenticating-authority", "eppn")) {
      if (StringUtils.isNotBlank(additionalInformation.get(key))) {
        providerAttributes.put(key, additionalInformation.get(key));
      }
    }
    enrichedExtSource.setAttributes(providerAttributes);
    identity.setIdentities(List.of(enrichedExtSource));
    return identity;
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  public List<UserExtSource> consolidateIdentityUsingToken(PerunSession sess, String token) throws PerunException {

    Map<String, Object> tokenData = lockTokenData(token);

    if (tokenData == null) {
      InvalidTokenException ex = new InvalidTokenException(
          "Your token for joining identities is no longer valid. Please retry from the start.");
      LOG.info("Token {} for joining identities is no longer valid for current identity: {}", StringUtils.join(
          Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
              sess.getPerunPrincipal().getExtSourceType()), " | "), token, ex);
      throw ex;
    }

    Map<String, Object> originalIdentity = readTokenIdentity(tokenData);
    Integer originalUserId = getTokenUserId(tokenData);
    User originalUser = null;
    if (originalUserId != null) {
      originalUser = perun.getUsersManagerBl().getUserById(sess, originalUserId);
    }
    User currentUser = sess.getPerunPrincipal().getUser();

    if (originalUser == null && currentUser == null) {
      IdentityUnknownException ex = new IdentityUnknownException(
          "Neither original or current identity is know to Perun. Please use at least one identity known to Perun.");
      ex.setLogin((String) originalIdentity.get("actor"));
      ex.setSource2((String) originalIdentity.get("extSourceName"));
      ex.setSourceType2((String) originalIdentity.get("extSourceType"));
      ex.setLogin2(sess.getPerunPrincipal().getActor());
      ex.setSource2(sess.getPerunPrincipal().getExtSourceName());
      ex.setSourceType2(sess.getPerunPrincipal().getExtSourceType());
      LOG.warn("None of identities is known to Perun. Current identity: {}, previous identity: {}",
          StringUtils.join(Arrays.asList(ex.getLogin(), ex.getSource(), ex.getSourceType()), " | "),
          StringUtils.join(Arrays.asList(ex.getLogin2(), ex.getSource2(), ex.getSourceType2()), " | "));
      throw ex;
    }

    Map<String, String> additionalAttributes = readAdditionalInformation(originalIdentity);
    String shibIdentityProvider =
        sess.getPerunPrincipal().getAdditionalInformations().get(UsersManagerBl.ORIGIN_IDENTITY_PROVIDER_KEY);

    boolean sameIdentity = false;

    if (shibIdentityProvider != null && EXT_SOURCES_MULTIPLE_IDENTIFIERS.contains(shibIdentityProvider) &&
        originalIdentity.get("extSourceName").equals(sess.getPerunPrincipal().getExtSourceName())) {

      String userAdditionalIdentifiers = sess.getPerunPrincipal().getAdditionalInformations()
          .get(UsersManagerBl.ADDITIONAL_IDENTIFIERS_ATTRIBUTE_NAME);
      String originalIdentityAdditionalIdentifiers =
          additionalAttributes.get(UsersManagerBl.ADDITIONAL_IDENTIFIERS_ATTRIBUTE_NAME);
      if (userAdditionalIdentifiers == null) {
        throw new InternalErrorException("Entry " + UsersManagerBl.ADDITIONAL_IDENTIFIERS_ATTRIBUTE_NAME +
                                         " is not defined in the principal's additional information. Either it was " +
                                         "not provided by external source" +
                                         " used for sign-in or the mapping configuration is wrong.");
      }
      List<String> identifiersInIntersection = BeansUtils.additionalIdentifiersIntersection(userAdditionalIdentifiers,
          originalIdentityAdditionalIdentifiers);
      if (!identifiersInIntersection.isEmpty()) {
        sameIdentity = true;
      }
    } else if (Objects.equals(originalIdentity.get("extSourceName"), sess.getPerunPrincipal().getExtSourceName()) &&
               Objects.equals(originalIdentity.get("actor"), sess.getPerunPrincipal().getActor()) &&
               Objects.equals(originalIdentity.get("extSourceType"), sess.getPerunPrincipal().getExtSourceType())) {
      sameIdentity = true;
    }

    if (sameIdentity) {
      IdentityIsSameException ex = new IdentityIsSameException(
          "You tried to join same identity with itself. Please try again but select different identity.");
      ex.setLogin(sess.getPerunPrincipal().getActor());
      ex.setSource(sess.getPerunPrincipal().getExtSourceName());
      ex.setSourceType(sess.getPerunPrincipal().getExtSourceType());
      LOG.warn("User tried to join identity with itself. Identity: {}",
          StringUtils.join(Arrays.asList(ex.getLogin(), ex.getSource(), ex.getSourceType()), " | "));
      throw ex;
    }

    if (originalUser != null && originalUser.equals(currentUser)) {
      IdentitiesAlreadyJoinedException ex =
          new IdentitiesAlreadyJoinedException("You already have both identities joined.");
      LOG.warn("User already have both identities joined. User: {}, Current identity: {}, Original identity: {}",
          originalUser, StringUtils.join(
              Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
                  sess.getPerunPrincipal().getExtSourceType()), " | "), StringUtils.join(
              Arrays.asList((String) originalIdentity.get("actor"), (String) originalIdentity.get("extSourceName"),
                  (String) originalIdentity.get("extSourceType")), " | "));
      throw ex;
    }

    if (originalUser != null && currentUser != null && !originalUser.equals(currentUser)) {
      IdentityAlreadyInUseException ex = new IdentityAlreadyInUseException(
          "Your identity is already associated with a different user. If you are really the same person," +
          " please contact support to help you.", originalUser, currentUser);
      LOG.warn("Identity to be joined is already used by different user. Current user: {}, Current identity: {}," +
               " Original user: {}, Original identity: {}", currentUser, StringUtils.join(
          Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
              sess.getPerunPrincipal().getExtSourceType()), " | "), originalUser, StringUtils.join(
          Arrays.asList((String) originalIdentity.get("actor"), (String) originalIdentity.get("extSourceName"),
              (String) originalIdentity.get("extSourceType")), " | "));
      throw ex;
    }

    UserExtSource newUes = null;
    User targetUser = currentUser != null ? currentUser : originalUser;
    // merge original identity into current user
    if (originalUser == null) {
      UserExtSource ues = createExtSourceAndUserExtSource(sess,
          currentUser, (String) originalIdentity.get("actor"),
          (String) originalIdentity.get("extSourceName"), (String) originalIdentity.get("extSourceType"),
          (Integer) originalIdentity.get("extSourceLoa"));
      ((PerunBlImpl) perun).setUserExtSourceAttributes(sess, ues, additionalAttributes);
      LOG.info("{} joined identities. Current identity: {}, Original identity: {}", currentUser, StringUtils.join(
          Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
              sess.getPerunPrincipal().getExtSourceType(), " | ")), StringUtils.join(
          Arrays.asList((String) originalIdentity.get("actor"), (String) originalIdentity.get("extSourceName"),
              (String) originalIdentity.get("extSourceType")), " | "));
      newUes = ues;
    }

    // merge current identity into original user
    if (currentUser == null) {
      UserExtSource ues = createExtSourceAndUserExtSource(sess,
          originalUser, sess.getPerunPrincipal().getActor(),
          sess.getPerunPrincipal().getExtSourceName(), sess.getPerunPrincipal().getExtSourceType(),
          sess.getPerunPrincipal().getExtSourceLoa());
      ((PerunBlImpl) perun).setUserExtSourceAttributes(sess, ues, sess.getPerunPrincipal().getAdditionalInformations());
      LOG.info("{} joined identities. Current identity: {}, Original identity: {}", originalUser, StringUtils.join(
          Arrays.asList(sess.getPerunPrincipal().getActor(), sess.getPerunPrincipal().getExtSourceName(),
              sess.getPerunPrincipal().getExtSourceType(), " | ")), StringUtils.join(
          Arrays.asList((String) originalIdentity.get("actor"), (String) originalIdentity.get("extSourceName"),
              (String) originalIdentity.get("extSourceType")), " | "));
      newUes = ues;
    }


    AuthzResolverBlImpl.refreshSession(sess);

    markTokenConsolidated(token, targetUser);

    if (BeansUtils.getCoreConfig().isSendIdentityAlerts()) {
      try {
        Utils.sendIdentityAddedAlerts(sess, newUes);
      } catch (Exception e) {
        LOG.error("Failed to send identity added alerts.", e);
      }
    }

    return perun.getUsersManagerBl().getUserExtSources(sess, sess.getPerunPrincipal().getUser());

  }

  /**
   * Convert RichUsers to EnrichedIdentity objects with obfuscated email address and limited set of ext sources. Service
   * users are removed from the list.
   *
   * @param list RichUsers to convert
   * @return list of EnrichedIdentities without service ones
   */
  private List<EnrichedIdentity> convertToEnrichedIdentities(List<RichUser> list) {

    List<EnrichedIdentity> result = new ArrayList<>();

    if (list != null && !list.isEmpty()) {

      for (RichUser u : list) {

        // skip service users
        if (u.isServiceUser()) {
          continue;
        }

        EnrichedIdentity identity = new EnrichedIdentity();
        identity.setName(u.getDisplayName());
        identity.setId(u.getId());

        for (Attribute a : u.getUserAttributes()) {

          if (MailManagerImpl.URN_USER_PREFERRED_MAIL.equals(a.getName())) {
            if (a.getValue() != null && !((String) a.getValue()).isEmpty()) {
              identity.setEmail(maskEmail((String) a.getValue()));
            }
          } else if ("urn:perun:user:attribute-def:def:organization".equals(a.getName())) {
            if (a.getValue() != null) {
              identity.setOrganization((String) a.getValue());
            }
          }

        }

        Set<EnrichedExtSource> es = new HashSet<>();
        for (UserExtSource ues : u.getUserExtSources()) {

          if (ues.getExtSource().getType().equals(ExtSourcesManagerEntry.EXTSOURCE_X509)) {
            es.add(new EnrichedExtSource(ues.getExtSource()));
          } else if (ues.getExtSource().getType().equals(ExtSourcesManagerEntry.EXTSOURCE_IDP)) {

            if (ues.getExtSource().getName().equals("https://extidp.cesnet.cz/idp/shibboleth")) {
              // FIXME - hack Social IdP to let us know proper identity source
              String type = ues.getLogin().split("@")[1].split("\\.")[0];
              ues.getExtSource().setName(
                  "https://extidp.cesnet.cz/idp/shibboleth&authnContextClassRef=urn:cesnet:extidp:authn:" + type);
            }

            /*WE NO LONGER WANT TO SPECIFY source IdPs for ELIXIR, just reference the proxy itself
            else if (ues.getExtSource().getName().equals("https://login.elixir-czech.org/idp/")) {
              // FIXME - hack Elixir proxy IdP to let us know proper identity source
              String type = ues.getLogin().split("@")[1];
              ues.getExtSource().setName("https://login.elixir-czech.org/idp/@" + type);
            }
           */
            // FOR FOREIGN PROXIES WHICH CREATES NEW IDENTITY ON ANY ATTRIBUTE CHANGE WE MUST USE SOURCING IDENTITY,
            // SO USER CAN RELATE
            try {
              Attribute uesAttr = perun.getAttributesManagerBl()
                  .getAttribute(registrarSession, ues, AttributesManager.NS_UES_ATTR_DEF + ":authenticating-authority");
              if (uesAttr.getValue() != null && !((String) uesAttr.getValue()).isEmpty()) {
                // clear ID so equals() used by Set<ExtSource> will merge same values by name
                ues.getExtSource().setId(0);
                ues.getExtSource().setName((String) uesAttr.getValue());
              }
            } catch (AttributeNotExistsException | WrongAttributeAssignmentException ex) {
              // don't care
            }
            Attribute nameAttr = null;
            try {
              nameAttr = perun.getAttributesManagerBl()
                  .getAttribute(registrarSession, ues, AttributesManager.NS_UES_ATTR_DEF + ":sourceIdPName");
            } catch (Exception e) {
              LOG.debug("Failed to get sourceIdpName attribute" + e);
            }
            var richExtSource = new EnrichedExtSource(ues.getExtSource());
            if (nameAttr != null && nameAttr.getValue() != null) {
              richExtSource.setAttributes(Map.of(nameAttr.getFriendlyName(), nameAttr.valueAsString()));
            } else {
              richExtSource.setAttributes(Collections.emptyMap());
            }
            es.add(richExtSource);
          } else if (ues.getExtSource().getType().equals(ExtSourcesManagerEntry.EXTSOURCE_KERBEROS)) {
            es.add(new EnrichedExtSource(ues.getExtSource()));
          }
        }
        identity.setIdentities(new ArrayList<>(es));

        result.add(identity);

      }

    }

    return result;

  }

  /**
   * Convert RichUsers to Identity objects with obfuscated email address and limited set of ext sources. Service users
   * are removed from the list.
   *
   * @param list RichUsers to convert
   * @return list of Identities without service ones
   */
  private List<Identity> convertToIdentities(List<RichUser> list) {
    List<EnrichedIdentity> enrichedIdentities = convertToEnrichedIdentities(list);
    List<Identity> identities = new ArrayList<>();
    for (EnrichedIdentity enrichedIdentity : enrichedIdentities) {
      Identity identity = new Identity();
      identity.setId(enrichedIdentity.getId());
      identity.setEmail(enrichedIdentity.getEmail());
      identity.setName(enrichedIdentity.getName());
      identity.setOrganization(enrichedIdentity.getOrganization());
      List<ExtSource> extSources = new ArrayList<>();
      for (EnrichedExtSource enrichedExtSource : enrichedIdentity.getIdentities()) {
        extSources.add(enrichedExtSource.getExtSource());
      }
      identity.setIdentities(extSources);
      identities.add(identity);
    }
    return identities;
  }

  /**
   * Creates ExtSource and UserExtSource if necessary for the purpose of joining users identities.
   *
   * @param sess          Session of user joining their identity  ( does not have to be same as the `user` param)
   * @param user          User to add UES to
   * @param actor         Actor to add
   * @param extSourceName ExtSource name to add
   * @param extSourceType ExtSource type to add
   * @param loa           loa in ext source
   * @return created UserExtSource
   * @throws PerunException when anything fails
   */
  private UserExtSource createExtSourceAndUserExtSource(PerunSession sess,
                                                        User user, String actor, String extSourceName,
                                                        String extSourceType, int loa) throws PerunException {

    ExtSource extSource = new ExtSource(extSourceName, extSourceType);
    try {
      extSource = perun.getExtSourcesManagerBl().getExtSourceByName(registrarSession, extSourceName);
    } catch (ExtSourceNotExistsException ex) {
      extSource = perun.getExtSourcesManagerBl().createExtSource(registrarSession, extSource, null);
    }

    UserExtSource ues = new UserExtSource();
    ues.setLogin(actor);
    ues.setLoa(loa);
    ues.setExtSource(extSource);
    ues.setUserId(user.getId());

    return perun.getUsersManagerBl().addUserExtSource(sess, user, ues);

  }

  /**
   * Check for similar rich users by name and email.
   *
   * @param sess PerunSession for authz with data to search by.
   * @return list of found Rich Users
   * @throws UserNotExistsException
   */
  private List<RichUser> findSimilarRichUsers(PerunSession sess) throws UserNotExistsException {
    // if user known, doesn't actually search and offer joining.
    if (sess.getPerunPrincipal().getUser() != null) {
      return new ArrayList<>();
    }

    // if user known, doesn't actually search and offer joining.
    try {
      perun.getUsersManagerBl().getUserByExtSourceInformation(sess, sess.getPerunPrincipal());
      return new ArrayList<>();
    } catch (Exception ex) {
      // we don't care, that search failed. That is actually OK case.
    }

    String name;
    String mail;

    Set<RichUser> res = new HashSet<>();

    List<String> attrNames = new ArrayList<>();
    attrNames.add("urn:perun:user:attribute-def:def:preferredMail");
    attrNames.add("urn:perun:user:attribute-def:def:organization");

    mail = sess.getPerunPrincipal().getAdditionalInformations().get("mail");

    if (mail != null && !mail.isEmpty()) {
      if (mail.contains(";")) {
        String[] mailSearch = mail.split(";");
        for (String m : mailSearch) {
          if (m != null && !m.isEmpty()) {
            res.addAll(perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(sess, m, attrNames));
          }
        }
      } else {
        res.addAll(perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(sess, mail, attrNames));
      }
    }

    // check by mail is more precise, so check by name only if nothing is found.
    if (res.isEmpty()) {

      name = sess.getPerunPrincipal().getAdditionalInformations().get("cn");

      if (name != null && !name.isEmpty()) {
        res.addAll(perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(sess, name, attrNames));
      }

      name = sess.getPerunPrincipal().getAdditionalInformations().get("displayName");

      if (name != null && !name.isEmpty()) {
        res.addAll(perun.getUsersManagerBl().findRichUsersWithAttributesByExactMatch(sess, name, attrNames));
      }

    }
    return new ArrayList<>(res);
  }

  @Override
  public String getConsolidatorToken(PerunSession sess) throws PerunException {

    Map<String, Object> value = new HashMap<>();

    String actor = sess.getPerunPrincipal().getActor();
    String extSourceName = sess.getPerunPrincipal().getExtSourceName();
    String extSourceType = sess.getPerunPrincipal().getExtSourceType();
    Integer extSourceLoa = sess.getPerunPrincipal().getExtSourceLoa();
    User user = sess.getPerunPrincipal().getUser();

    value.put("actor", actor);
    value.put("extSourceName", extSourceName);
    value.put("extSourceType", extSourceType);
    value.put("extSourceLoa", extSourceLoa);
    value.put("additionalInformation", getTokenAdditionalInformation(sess));

    byte[] tokenBytes = new byte[32];
    TOKEN_RANDOM.nextBytes(tokenBytes);
    String token = Base64.getUrlEncoder().withoutPadding().encodeToString(tokenBytes);

    String identityJson = objectMapper.writeValueAsString(value);
    try {
      int newId = Utils.getNewId(jdbc, "consolidator_tokens_id_seq");
      jdbc.update("insert into consolidator_tokens(id, token, actor, ext_source_name, ext_source_type, " +
                     "ext_source_loa, user_id, additional_information, expiration, created_by) " +
                     "values (?, ?, ?, ?, ?, ?, ?, ?::jsonb, now() + interval '5 minutes', ?)",
          newId, token, actor, extSourceName, extSourceType, extSourceLoa, user != null ? user.getId() : null,
          identityJson, sess.getPerunPrincipal().getActor());
    } catch (RuntimeException ex) {
      throw new InternalErrorException(ex);
    }

    return token;

  }

  /**
   * Retrieves whole application object from DB (authz in parent methods)
   *
   * @param sess  PerunSession for Authz and to resolve User
   * @param vo    VO to get application for
   * @param group Group
   * @return application object / null if not exists
   */
  private Application getLatestApplication(PerunSession sess, Vo vo, Group group, Application.AppType type) {
    List<Application> allApplications = new ArrayList<>();
    if (group != null) {
      allApplications.addAll(
          jdbc.query(RegistrarManagerImpl.APP_SELECT + " where a.vo_id=? and a.group_id=? and a.apptype=?",
              RegistrarManagerImpl.APP_MAPPER, vo.getId(), group.getId(), String.valueOf(type)));
    } else {
      allApplications.addAll(jdbc.query(RegistrarManagerImpl.APP_SELECT + " where a.vo_id=? and a.apptype=?",
          RegistrarManagerImpl.APP_MAPPER, vo.getId(), String.valueOf(type)));
    }

    List<Application> userApplications = registrarManager.filterPrincipalApplications(sess, allApplications);

    if (userApplications.isEmpty()) {
      return null;
    } else {
      return userApplications.stream().max(comparing(Application::getId)).get();
    }
  }

  protected void initialize() throws PerunException {

    // gets session for a system principal "perunRegistrar"
    final PerunPrincipal pp = new PerunPrincipal("perunRegistrar", ExtSourcesManager.EXTSOURCE_NAME_INTERNAL,
        ExtSourcesManager.EXTSOURCE_INTERNAL);
    registrarSession = perun.getPerunSession(pp, new PerunClient());

  }

  public void setDataSource(DataSource dataSource) {
    this.jdbc = new JdbcPerunTemplate(dataSource);
    this.jdbc.setQueryTimeout(BeansUtils.getCoreConfig().getQueryTimeout());
  }

  public void setRegistrarManager(RegistrarManager registrarManager) {
    this.registrarManager = registrarManager;
  }

  private Map<String, Object> getUnclaimedTokenData(String token) {
    return queryTokenData(
        "select actor as actor, ext_source_name as ext_source_name, ext_source_type as ext_source_type, " +
            "additional_information::text as additional_information from consolidator_tokens " +
            "where token=? and expiration > now() and consolidated_at is null",
        token);
  }

  private Map<String, Object> lockTokenData(String token) {
    return queryTokenData(TOKEN_LOCK_SELECT_QUERY, token);
  }

  private Map<String, Object> queryTokenData(String query, String token) {
    try {
      return jdbc.queryForMap(query, token);
    } catch (EmptyResultDataAccessException ex) {
      return null;
    } catch (RuntimeException ex) {
      throw new InternalErrorException(ex);
    }
  }

  private Map<String, String> getTokenAdditionalInformation(PerunSession sess) {
    Map<String, String> tokenInformation =
        new HashMap<>(sess.getPerunPrincipal().getAdditionalInformations());
    tokenInformation.remove(PerunPrincipal.ACCESS_TOKEN);
    return tokenInformation;
  }

  private Map<String, String> readAdditionalInformation(Map<String, Object> originalIdentity) {
    Map<String, String> additionalInformation = objectMapper.convertValue(originalIdentity.get("additionalInformation"),
        new TypeReference<LinkedHashMap<String, String>>() {
        });
    return additionalInformation != null ? additionalInformation : Collections.emptyMap();
  }

  private String maskEmails(String emails) {
    if (emails == null || emails.isBlank()) {
      return null;
    }
    List<String> maskedEmails = new ArrayList<>();
    for (String email : emails.split(";")) {
      if (!email.isBlank()) {
        maskedEmails.add(maskEmail(email.trim()));
      }
    }
    return String.join("; ", maskedEmails);
  }

  private String maskEmail(String email) {
    String[] parts = email.split("@", 2);
    if (parts.length != 2) {
      return email;
    }
    String localPart = parts[0];
    if (localPart.length() > 2) {
      localPart = localPart.substring(0, 1) + "****" + localPart.substring(localPart.length() - 1);
    }
    return localPart + "@" + parts[1];
  }

  private Integer getTokenUserId(Map<String, Object> tokenData) {
    Object userId = tokenData.get("user_id");
    if (userId instanceof Integer) {
      return (Integer) userId;
    }
    return null;
  }

  private Map<String, Object> readTokenIdentity(Map<String, Object> tokenData) {
    Object rawIdentity = tokenData.get("additional_information");
    if (rawIdentity == null) {
      return new LinkedHashMap<>();
    }
    try {
      if (rawIdentity instanceof String) {
        return objectMapper.readValue((String) rawIdentity, new TypeReference<LinkedHashMap<String, Object>>() {
        });
      }
      return objectMapper.convertValue(rawIdentity, new TypeReference<LinkedHashMap<String, Object>>() {
      });
    } catch (Exception ex) {
      throw new InternalErrorException(ex);
    }
  }

  private void markTokenConsolidated(String token, User targetUser) {
    try {
      int updatedRows = jdbc.update(
          "update consolidator_tokens set consolidated_at=now(), user_id=coalesce(user_id, ?) " +
              "where token=? and consolidated_at is null",
          targetUser.getId(), token);
      if (updatedRows != 1) {
        throw new InternalErrorException("Failed to mark consolidator token as used.");
      }
    } catch (RuntimeException ex) {
      throw new InternalErrorException(ex);
    }
  }
}
