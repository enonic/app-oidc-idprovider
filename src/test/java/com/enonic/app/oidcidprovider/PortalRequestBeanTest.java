package com.enonic.app.oidcidprovider;

import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import com.enonic.xp.app.ApplicationKey;
import com.enonic.xp.portal.PortalRequest;
import com.enonic.app.oidcidprovider.mapper.ContextMapper;
import com.enonic.xp.resource.ResourceKey;
import com.enonic.xp.script.bean.BeanContext;
import com.enonic.xp.script.serializer.MapGenerator;
import com.enonic.xp.web.HttpStatus;
import com.enonic.xp.web.WebException;
import com.enonic.xp.web.vhost.VirtualHost;
import com.enonic.xp.web.vhost.VirtualHostHelper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class PortalRequestBeanTest
{
    private static final String CONTEXT_KEY = "com.enonic.app.oidcidprovider.context";

    private final Map<String, Object> attributes = new HashMap<>();

    /**
     * The session's attributes; null while the request has no session.
     */
    private Map<String, Object> sessionAttributes;

    private PortalRequest portalRequest;

    private PortalRequestBean bean;

    private boolean accepted;

    private Set<String> askedAudience;

    private String askedSelf;

    private String askedRequestUrl;

    private int asked;

    @BeforeEach
    public void setUp()
    {
        final HttpServletRequest rawRequest =
            (HttpServletRequest) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[]{HttpServletRequest.class},
                                                         ( proxy, method, args ) -> switch ( method.getName() )
                                                         {
                                                             case "getAttribute" -> attributes.get( (String) args[0] );
                                                             case "setAttribute" -> attributes.put( (String) args[0], args[1] );
                                                             case "getSession" -> session( args.length == 0 || (Boolean) args[0] );
                                                             default -> null;
                                                         } );
        portalRequest = new PortalRequest();
        portalRequest.setRawRequest( rawRequest );
        portalRequest.setScheme( "https" );
        portalRequest.setHost( "api.example.com" );
        portalRequest.setPort( 443 );

        bean = new PortalRequestBean();
        bean.initialize( new BeanContext()
        {
            @Override
            public ApplicationKey getApplicationKey()
            {
                return ApplicationKey.from( "com.enonic.app.oidcidprovider" );
            }

            @Override
            public ResourceKey getResourceKey()
            {
                return null;
            }

            @Override
            public <T> Supplier<T> getBinding( final Class<T> type )
            {
                return () -> type.cast( portalRequest );
            }

            @Override
            public <T> Supplier<T> getService( final Class<T> type )
            {
                return () -> null;
            }
        } );
    }

    /**
     * The request's session, made when asked to and there is none, as a servlet container would.
     */
    private HttpSession session( final boolean create )
    {
        if ( sessionAttributes == null )
        {
            if ( !create )
            {
                return null;
            }
            sessionAttributes = new HashMap<>();
        }
        return (HttpSession) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[]{HttpSession.class},
                                                     ( proxy, method, args ) -> switch ( method.getName() )
                                                     {
                                                         case "getAttribute" -> sessionAttributes.get( (String) args[0] );
                                                         case "setAttribute" -> sessionAttributes.put( (String) args[0], args[1] );
                                                         case "removeAttribute" -> sessionAttributes.remove( (String) args[0] );
                                                         default -> null;
                                                     } );
    }

    private void storeContext( final String state )
    {
        bean.storeContext( state, "nonce-" + state, "https://example.com/" + state, "https://example.com/_/idprovider/oidc", "verifier-" + state );
    }

    @SuppressWarnings("unchecked")
    private Set<String> storedStates()
    {
        final Map<String, ?> contexts = (Map<String, ?>) sessionAttributes.get( CONTEXT_KEY );
        return contexts == null ? Set.of() : contexts.keySet();
    }

    /**
     * The context as the script sees it: what the mapper writes, flat.
     */
    private Map<String, Object> removeContext( final String state )
    {
        final Map<String, Object> values = new HashMap<>();
        final ContextMapper mapper = bean.removeContext( state );
        mapper.serialize( (MapGenerator) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[]{MapGenerator.class},
                                                                 ( proxy, method, args ) -> {
                                                                     if ( "value".equals( method.getName() ) && args.length == 2 )
                                                                     {
                                                                         values.put( (String) args[0], args[1] );
                                                                     }
                                                                     return proxy;
                                                                 } ) );
        return values;
    }

    private WebException removeContextFails( final String state )
    {
        return assertThrows( WebException.class, () -> bean.removeContext( state ) );
    }

    @Test
    public void eachTabCompletesItsOwnLogin()
    {
        storeContext( "state1" );
        storeContext( "state2" );

        assertEquals( "https://example.com/state1", removeContext( "state1" ).get( "originalUrl" ) );
        assertEquals( "https://example.com/state2", removeContext( "state2" ).get( "originalUrl" ) );
    }

    @Test
    public void theTabsMayFinishInAnyOrder()
    {
        storeContext( "state1" );
        storeContext( "state2" );

        assertEquals( "nonce-state2", removeContext( "state2" ).get( "nonce" ) );
        assertEquals( "nonce-state1", removeContext( "state1" ).get( "nonce" ) );
    }

    @Test
    public void aStateNotStoredIsRefusedAndTheOthersKept()
    {
        storeContext( "state1" );

        final WebException e = removeContextFails( "other" );

        assertEquals( HttpStatus.CONFLICT, e.getStatus() );
        assertEquals( "Invalid state parameter", e.getMessage() );
        assertEquals( Set.of( "state1" ), storedStates() );
    }

    @Test
    public void aCallbackWithoutAFlowIsRefused()
    {
        session( true );

        final WebException e = removeContextFails( "state1" );

        assertEquals( HttpStatus.CONFLICT, e.getStatus() );
        assertEquals( "Invalid authentication flow", e.getMessage() );
    }

    @Test
    public void aStateIsConsumedOnce()
    {
        storeContext( "state1" );
        bean.removeContext( "state1" );

        assertEquals( HttpStatus.CONFLICT, removeContextFails( "state1" ).getStatus() );
    }

    @Test
    public void aCallbackWithoutASessionIsUnauthorized()
    {
        assertEquals( HttpStatus.UNAUTHORIZED, removeContextFails( "state1" ).getStatus() );
    }

    @Test
    public void theLastFlowTakenLeavesNothingInTheSession()
    {
        storeContext( "state1" );
        bean.removeContext( "state1" );

        assertNull( sessionAttributes.get( CONTEXT_KEY ) );
    }

    /**
     * A virtual host that records what it is asked and answers as the test says: the rule is XP's.
     */
    @SuppressWarnings("unchecked")
    private void virtualHost( final String requestedPath )
    {
        final VirtualHost virtualHost =
            (VirtualHost) Proxy.newProxyInstance( getClass().getClassLoader(), new Class<?>[]{VirtualHost.class}, ( proxy, method, args ) -> {
                if ( "acceptsAudience".equals( method.getName() ) )
                {
                    asked++;
                    askedAudience = (Set<String>) args[0];
                    askedSelf = (String) args[1];
                    askedRequestUrl = (String) args[2];
                    return accepted;
                }
                return null;
            } );
        VirtualHostHelper.setVirtualHost( portalRequest.getRawRequest(), virtualHost );
        VirtualHostHelper.setRequestedPath( portalRequest.getRawRequest(), requestedPath );
    }

    @Test
    public void asksXpWithTheAudiencesAndTheUrlAsTheClientSentIt()
    {
        virtualHost( "/api/mcp/" );
        accepted = true;

        assertTrue( bean.acceptsAudience( List.of( "https://api.example.com/api/mcp/", "https://tenant.example.com/userinfo" ) ) );

        assertEquals( Set.of( "https://api.example.com/api/mcp/", "https://tenant.example.com/userinfo" ), askedAudience );
        assertEquals( "https://api.example.com/api/mcp/", askedRequestUrl, "the trailing slash is kept, the default port left out" );
    }

    @Test
    public void xpDecides()
    {
        virtualHost( "/api/mcp" );
        accepted = false;

        assertFalse( bean.acceptsAudience( List.of( "https://api.example.com/api/other" ) ) );
        assertEquals( 1, asked );
    }

    @Test
    public void aPortThatIsNotTheSchemesDefaultIsNamed()
    {
        portalRequest.setScheme( "http" );
        portalRequest.setHost( "localhost" );
        portalRequest.setPort( 8080 );
        virtualHost( "/api/mcp" );
        accepted = true;

        bean.acceptsAudience( List.of( "http://localhost:8080/api/mcp" ) );

        assertEquals( "http://localhost:8080/api/mcp", askedRequestUrl );
    }

    @Test
    public void noneOfTheAudiencesCountsAsXpsOwnName()
    {
        virtualHost( "/api/mcp" );
        accepted = true;

        bean.acceptsAudience( List.of( "", "-", "xp" ) );

        assertFalse( askedAudience.contains( askedSelf ) );
    }

    @Test
    public void aPathThatIsNotCanonicalNamesNoUrl()
    {
        virtualHost( null );
        accepted = false;

        assertFalse( bean.acceptsAudience( List.of( "https://api.example.com/api/mcp" ) ) );
        assertNull( askedRequestUrl );
    }

    @Test
    public void aTokenForNoAudienceIsRefusedWithoutAsking()
    {
        virtualHost( "/api/mcp" );
        accepted = true;

        assertFalse( bean.acceptsAudience( List.of() ) );
        assertEquals( 0, asked );
    }

    @Test
    public void withoutAVirtualHostNothingIsAccepted()
    {
        assertFalse( bean.acceptsAudience( List.of( "https://api.example.com/api/mcp" ) ) );
    }
}
