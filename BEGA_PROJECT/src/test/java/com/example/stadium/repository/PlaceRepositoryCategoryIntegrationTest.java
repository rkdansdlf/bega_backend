package com.example.stadium.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.stadium.entity.Place;
import com.example.stadium.entity.Stadium;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;

@DataJpaTest(properties = {"spring.flyway.enabled=false", "spring.jpa.hibernate.ddl-auto=create-drop"})
class PlaceRepositoryCategoryIntegrationTest {

    @Autowired private EntityManager entityManager;
    @Autowired private PlaceRepository placeRepository;

    @BeforeEach
    void setUp() {
        Stadium stadium = Stadium.builder().stadiumId("TEST_PARK").stadiumName("Test Park").build();
        Stadium other = Stadium.builder().stadiumId("OTHER_PARK").stadiumName("Other Park").build();
        entityManager.persist(stadium);
        entityManager.persist(other);
        persistPlace(stadium, "food", "Canonical food fixture");
        persistPlace(stadium, "음식점", "Restaurant fixture");
        persistPlace(stadium, "매점", "Concession fixture");
        persistPlace(other, "음식점", "Other park restaurant fixture");
        entityManager.flush();
        entityManager.clear();
    }

    @Test
    void foodIncludesCanonicalAndRestaurantCategoriesForTheRequestedStadium() {
        assertThat(placeRepository.findByStadium_StadiumIdAndCategory("TEST_PARK", "food"))
                .extracting(Place::getCategory)
                .containsExactlyInAnyOrder("food", "음식점");
        assertThat(placeRepository.findByStadiumNameAndCategory("Test Park", "food"))
                .extracting(Place::getCategory)
                .containsExactlyInAnyOrder("food", "음식점");
    }

    @Test
    void otherCategoriesStillUseTheirExactValues() {
        assertThat(placeRepository.findByStadium_StadiumIdAndCategory("TEST_PARK", "delivery")).isEmpty();
        assertThat(placeRepository.findByStadiumNameAndCategory("Test Park", "음식점"))
                .extracting(Place::getName)
                .containsExactly("Restaurant fixture");
    }

    private void persistPlace(Stadium stadium, String category, String name) {
        entityManager.persist(Place.builder()
                .stadium(stadium)
                .category(category)
                .name(name)
                .lat(1.0)
                .lng(1.0)
                .build());
    }
}
