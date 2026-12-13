package com.example.stadium.service;

import com.example.auth.repository.UserRepository;
import com.example.stadium.dto.PlaceDto;
import com.example.stadium.dto.StadiumDto;
import com.example.stadium.dto.StadiumDetailDto;
import com.example.stadium.entity.Place;
import com.example.stadium.entity.Stadium;
import com.example.stadium.favorite.entity.UserStadiumFavorite;
import com.example.stadium.exception.StadiumNotFoundException;
import com.example.stadium.repository.PlaceRepository;
import com.example.stadium.repository.StadiumRepository;
import com.example.stadium.favorite.repository.UserStadiumFavoriteRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.example.common.config.CacheConfig.*;

import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class StadiumService {

    private final StadiumRepository stadiumRepository;
    private final PlaceRepository placeRepository;
    private final UserRepository userRepository;
    private final UserStadiumFavoriteRepository favoriteRepository;

    @Cacheable(value = STADIUMS, key = "'all'")
    public List<StadiumDto> getAllStadiums() {
        return stadiumRepository.findAll().stream()
                .filter(stadium -> stadium.getLat() != null && stadium.getLng() != null)
                .map(this::convertToDto)
                .collect(Collectors.toList());
    }

    @Cacheable(value = STADIUMS, key = "#stadiumId")
    public StadiumDetailDto getStadiumDetail(String stadiumId) {
        Stadium stadium = stadiumRepository.findById(stadiumId)
                .orElseThrow(() -> new StadiumNotFoundException(stadiumId));

        List<Place> places = placeRepository.findByStadiumIdWithSort(stadiumId);

        return StadiumDetailDto.builder()
                .stadiumId(stadium.getStadiumId())
                .stadiumName(stadium.getStadiumName())
                .team(stadium.getTeam())
                .lat(stadium.getLat())
                .lng(stadium.getLng())
                .address(stadium.getAddress())
                .phone(stadium.getPhone())
                .places(places.stream().map(this::convertPlaceToDto).collect(Collectors.toList()))
                .build();
    }

    public StadiumDetailDto getStadiumDetailByName(String stadiumName) {
        Stadium stadium = stadiumRepository.findByStadiumName(stadiumName)
                .orElseThrow(() -> new StadiumNotFoundException("경기장명", stadiumName));

        return getStadiumDetail(stadium.getStadiumId());
    }

    @Cacheable(value = STADIUM_PLACES, key = "#stadiumId + ':' + #category")
    public List<PlaceDto> getPlacesByStadiumAndCategory(String stadiumId, String category) {
        return placeRepository.findByStadium_StadiumIdAndCategory(stadiumId, category).stream()
                .map(this::convertPlaceToDto)
                .collect(Collectors.toList());
    }

    @Cacheable(value = STADIUM_PLACES, key = "#stadiumName + ':' + #category")
    public List<PlaceDto> getPlacesByStadiumNameAndCategory(String stadiumName, String category) {
        return placeRepository.findByStadiumNameAndCategory(stadiumName, category).stream()
                .map(this::convertPlaceToDto)
                .collect(Collectors.toList());
    }

    @Cacheable(value = STADIUM_PLACES, key = "#stadiumId + ':all'")
    public List<PlaceDto> getPlacesByStadium(String stadiumId) {
        return placeRepository.findByStadiumIdWithSort(stadiumId).stream()
                .map(this::convertPlaceToDto)
                .collect(Collectors.toList());
    }

    public List<PlaceDto> getAllPlaces() {
        return placeRepository.findAllWithStadium().stream()
                .map(this::convertPlaceToDto)
                .collect(Collectors.toList());
    }

    // ─── 즐겨찾기 ─────────────────────────────────────────────────────────────

    // 즐겨찾기는 야구 데이터가 아니라 사용자 생성 데이터라 primary(app-db) 로 옮겼다
    // (2026-08-15). 따라서 stadiumTransactionManager 가 아니라 기본 트랜잭션 매니저를
    // 쓴다. 이 메서드들은 favoriteRepository 만 건드리므로 stadium 유닛과 한 트랜잭션에
    // 묶이는 지점이 없다.
    @Transactional
    public void addFavorite(Long userId, String stadiumId) {
        // 사용자 행을 잠가 같은 사용자의 동시 추가 요청을 직렬화한다.
        userRepository.findByIdForWrite(userId);
        if (!favoriteRepository.existsByUserIdAndStadiumId(userId, stadiumId)) {
            favoriteRepository.save(new UserStadiumFavorite(userId, stadiumId));
        }
    }

    @Transactional
    public void removeFavorite(Long userId, String stadiumId) {
        favoriteRepository.deleteByUserIdAndStadiumId(userId, stadiumId);
    }

    public boolean isFavorited(Long userId, String stadiumId) {
        return favoriteRepository.existsByUserIdAndStadiumId(userId, stadiumId);
    }

    public List<String> getFavoriteStadiumIds(Long userId) {
        return favoriteRepository.findByUserId(userId).stream()
                .map(UserStadiumFavorite::getStadiumId)
                .collect(Collectors.toList());
    }

    // ─── 내부 변환 ────────────────────────────────────────────────────────────

    private StadiumDto convertToDto(Stadium stadium) {
        return StadiumDto.builder()
                .stadiumId(stadium.getStadiumId())
                .stadiumName(stadium.getStadiumName())
                .team(stadium.getTeam())
                .lat(stadium.getLat())
                .lng(stadium.getLng())
                .address(stadium.getAddress())
                .phone(stadium.getPhone())
                .build();
    }

    private PlaceDto convertPlaceToDto(Place place) {
        return PlaceDto.builder()
                .id(place.getId())
                .stadiumName(place.getStadium().getStadiumName())
                .category(place.getCategory())
                .name(place.getName())
                .description(place.getDescription())
                .lat(place.getLat())
                .lng(place.getLng())
                .address(place.getAddress())
                .phone(place.getPhone())
                .rating(place.getRating() != null ? place.getRating().doubleValue() : null)
                .openTime(place.getOpenTime())
                .closeTime(place.getCloseTime())
                .build();
    }
}
