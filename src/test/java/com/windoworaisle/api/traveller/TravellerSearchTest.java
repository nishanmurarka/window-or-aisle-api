package com.windoworaisle.api.traveller;

import com.windoworaisle.api.DatabaseTest;
import com.windoworaisle.api.itinerary.ItineraryRepository;
import com.windoworaisle.api.profile.dto.CreateProfileRequest;
import com.windoworaisle.api.profile.service.UserProfileService;
import com.windoworaisle.api.security.TokenService;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.oauth2.jwt.*;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class TravellerSearchTest extends DatabaseTest {
    private static final String PATH="/api/v1/travellers/search";
    private final OffsetDateTime departure=OffsetDateTime.now(ZoneOffset.UTC).plusDays(10).withNano(0)
            .plusSeconds(new Random().nextInt(100000));
    @Autowired TravellerSearchService search;
    @Autowired UserProfileService profiles;
    @Autowired JwtEncoder encoder;
    @MockitoSpyBean ItineraryRepository trips;

    SearchRequest trip(String flight) { return new SearchRequest("blr","ccu",departure,"6e",flight); }
    UUID complete() {
        UUID id=account();
        profiles.update(id,new CreateProfileRequest("Traveller",31,"Private","Pilot",List.of("Music")));
        return id;
    }
    int count(UUID id) {return db.queryForObject("SELECT count(*) FROM itineraries WHERE user_id=?",Integer.class,id);}

    @Test void rejectsInvalidCredentialsAndSession() throws Exception {
        var id=complete();
        String good=signer.issue(id);
        for(String token:List.of("google-access-token",good.substring(0,good.lastIndexOf('.')+1)+"AA",
                jwt(id,"google","windoworaisle-api",900),jwt(id,"windoworaisle","another-api",900),
                jwt(id,"windoworaisle","windoworaisle-api",-60))) {
            mvc.perform(post(PATH).header("Authorization","Bearer "+token)).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
        }
        var session=new MockHttpSession();
        session.setAttribute("SPRING_SECURITY_CONTEXT",new SecurityContextImpl(new TestingAuthenticationToken(id,"","ROLE_USER")));
        mvc.perform(post(PATH).session(session)).andExpect(status().isUnauthorized());
        mvc.perform(post(PATH)).andExpect(status().isUnauthorized());
        assertThat(count(id)).isZero();
    }

    String jwt(UUID id,String issuer,String audience,int expires) {
        var now=Instant.now();
        return encoder.encode(JwtEncoderParameters.from(JwtClaimsSet.builder().issuer(issuer).subject(id.toString())
                .audience(List.of(audience)).issuedAt(now.minusSeconds(100)).expiresAt(now.plusSeconds(expires)).build())).getTokenValue();
    }

    @Test void guardAndValidationPrecedeWrites() throws Exception {
        var id=account();
        String bearer="Bearer "+signer.issue(id);
        String valid=json.writeValueAsString(trip(null));
        mvc.perform(post(PATH).header("Authorization",bearer).contentType("application/json").content(valid))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("PROFILE_INCOMPLETE"))
                .andExpect(jsonPath("$.missingFields").isNotEmpty());
        mvc.perform(put("/api/v1/users/me/profile").header("Authorization",bearer).contentType("application/json")
                .content(json.writeValueAsBytes(new CreateProfileRequest("Traveller",24,"Private","Pilot",List.of("Music")))))
                .andExpect(status().isOk());
        for(var invalid:List.of(new SearchRequest("BLR","BLR",departure,"6E",null),
                new SearchRequest("AB","CCU",departure,"6E",null),new SearchRequest("BLR","CCU",departure.minusYears(1),"6E",null),
                trip("AI123"), new SearchRequest("BLR","CCU",departure,"!",null))) {
            mvc.perform(post(PATH).header("Authorization",bearer).contentType("application/json").content(json.writeValueAsBytes(invalid)))
                    .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        }
        mvc.perform(post(PATH+"?size=101").header("Authorization",bearer).contentType("application/json").content(valid))
                .andExpect(status().isBadRequest());
        assertThat(count(id)).isZero();
    }

    @Test void idempotentMatchingAndPrivacy() throws Exception {
        var me=complete();
        var other=complete();
        var empty=search.search(me,trip(null),0,20);
        assertThat(empty.travellers()).isEmpty();
        search.search(other,trip("6E123"),0,20);
        search.search(other,trip("6E124"),0,20);
        var offsetTrip=new SearchRequest("BLR","CCU",departure.withOffsetSameInstant(ZoneOffset.ofHoursMinutes(5,30)),"6E",null);
        var result=search.search(me,offsetTrip,0,20);
        assertThat(result.itineraryId()).isEqualTo(empty.itineraryId());
        assertThat(result.travellers()).extracting(TravellerSearchService.Traveller::userId).containsExactly(other);
        assertThat(search.search(me,trip("6E777"),0,20).travellers()).isEmpty();
        assertThat(count(me)).isEqualTo(2);
        for(var different:List.of(new SearchRequest("BOM","CCU",departure,"6E",null),
                new SearchRequest("BLR","CCU",departure,"AI",null),new SearchRequest("BLR","CCU",departure.plusHours(1),"6E",null))) {
            assertThat(search.search(me,different,0,20).travellers()).isEmpty();
        }
        var payload=json.valueToTree(trip(null));
        ((com.fasterxml.jackson.databind.node.ObjectNode)payload).put("userId",other.toString());
        mvc.perform(post(PATH).header("Authorization","Bearer "+signer.issue(me)).contentType("application/json")
                .content(json.writeValueAsBytes(payload))).andExpect(status().isOk())
                .andExpect(jsonPath("$.itineraryId").value(empty.itineraryId().toString()))
                .andExpect(jsonPath("$.travellers[0].email").doesNotExist()).andExpect(jsonPath("$.travellers[0].age").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].gender").doesNotExist())
                .andExpect(jsonPath("$.travellers[0].role").doesNotExist());
        db.update("UPDATE itineraries SET discoverable=false WHERE user_id=?",other);
        assertThat(search.search(me,trip(null),0,20).travellers()).isEmpty();
        db.update("UPDATE itineraries SET discoverable=true WHERE user_id=?",other);
        db.update("UPDATE user_profiles SET profession=NULL WHERE id=?",other);
        assertThat(search.search(me,trip(null),0,20).travellers()).isEmpty();
        assertThat(db.queryForObject("SELECT count(*) FROM pg_indexes WHERE tablename='itineraries' AND indexname='itinerary_user_idx'",Integer.class)).isOne();
    }

    @Test void paginatesDistinctMatchesDeterministically() {
        var me=complete();
        var first=complete();
        var second=complete();
        search.search(first,trip("6E123"),0,20);
        search.search(first,trip("6E124"),0,20);
        search.search(second,trip("6E125"),0,20);
        var page0=search.search(me,trip(null),0,1);
        var page1=search.search(me,trip(null),1,1);
        assertThat(page0.hasNext()).isTrue();
        assertThat(page0.travellers()).extracting(TravellerSearchService.Traveller::userId).containsExactly(first);
        assertThat(page1.hasNext()).isFalse();
        assertThat(page1.travellers()).extracting(TravellerSearchService.Traveller::userId).containsExactly(second);
    }

    @Test void concurrencyAndRollback() throws Exception {
        var id=complete();
        try(var pool=Executors.newFixedThreadPool(2)) {
            var a=pool.submit(()->search.search(id,trip(null),0,20));
            var b=pool.submit(()->search.search(id,trip(null),0,20));
            assertThat(a.get().itineraryId()).isEqualTo(b.get().itineraryId());
        }
        assertThat(count(id)).isOne();
        doThrow(new IllegalStateException("test matching failure")).when(trips)
            .matches(eq(id),anyString(),anyString(),any(),anyString(),eq("6E999"),anyInt(),anyLong());
        assertThatThrownBy(()->search.search(id,trip("6E999"),0,20)).isInstanceOf(IllegalStateException.class);
        assertThat(count(id)).isOne();
    }
}
